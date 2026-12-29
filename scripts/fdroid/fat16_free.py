#!/usr/bin/env python3
"""Validate and zero unallocated clusters in Ventoy's 32 MiB FAT16 image.

The image is a partition-less FAT16 filesystem labelled VTOYEFI.  All geometry,
bounds, and FAT-copy checks run before any byte is written, so malformed images
are rejected without modification.
"""
from __future__ import annotations

import argparse
import os
import struct
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO

IMAGE_SIZE = 32 * 1024 * 1024
SECTOR_SIZE = 512
EXPECTED_TOTAL_SECTORS = IMAGE_SIZE // SECTOR_SIZE
FAT16_MIN_CLUSTERS = 4085
FAT16_MAX_CLUSTERS = 65524
FAT_BAD_CLUSTER = 0xFFF7
FAT_EOC_MIN = 0xFFF8
CHUNK_SIZE = 1024 * 1024


class Fat16Error(ValueError):
    """Raised when a FAT16 image does not match the expected geometry."""


@dataclass(frozen=True)
class Fat16Layout:
    bytes_per_sector: int
    sectors_per_cluster: int
    reserved_sectors: int
    fat_count: int
    root_entries: int
    total_sectors: int
    sectors_per_fat: int
    media: int
    fat_offset: int
    fat_size: int
    root_offset: int
    root_size: int
    data_offset: int
    cluster_count: int
    cluster_size: int


@dataclass(frozen=True)
class Fat16State:
    layout: Fat16Layout
    entries: tuple[int, ...]


def _u16(data: bytes, offset: int) -> int:
    return struct.unpack_from("<H", data, offset)[0]


def _u32(data: bytes, offset: int) -> int:
    return struct.unpack_from("<I", data, offset)[0]


def _parse_header(header: bytes, file_size: int) -> Fat16Layout:
    if len(header) != SECTOR_SIZE:
        raise Fat16Error("image is too small for a FAT16 boot sector")
    if file_size != IMAGE_SIZE:
        raise Fat16Error(
            f"expected a 32 MiB image ({IMAGE_SIZE} bytes), got {file_size} bytes"
        )
    if header[510:512] != b"\x55\xaa":
        raise Fat16Error("missing FAT boot-sector signature")
    if header[0] not in (0xEB, 0xE9):
        raise Fat16Error("missing FAT boot jump instruction")
    if header[0x26] != 0x29:
        raise Fat16Error("missing extended FAT boot signature")

    bytes_per_sector = _u16(header, 0x0B)
    sectors_per_cluster = header[0x0D]
    reserved_sectors = _u16(header, 0x0E)
    fat_count = header[0x10]
    root_entries = _u16(header, 0x11)
    total16 = _u16(header, 0x13)
    media = header[0x15]
    sectors_per_fat = _u16(header, 0x16)
    hidden_sectors = _u32(header, 0x1C)
    total32 = _u32(header, 0x20)

    if bytes_per_sector != SECTOR_SIZE:
        raise Fat16Error(f"expected {SECTOR_SIZE}-byte sectors, got {bytes_per_sector}")
    if sectors_per_cluster != 1:
        raise Fat16Error(
            f"expected 1 sector per cluster, got {sectors_per_cluster}"
        )
    if reserved_sectors != 1:
        raise Fat16Error(
            f"expected 1 reserved sector, got {reserved_sectors}"
        )
    if fat_count != 2:
        raise Fat16Error(f"expected 2 FAT copies, got {fat_count}")
    if root_entries == 0:
        raise Fat16Error("root directory entries must be nonzero")
    if media not in (0xF0, 0xF8, 0xF9, 0xFA, 0xFB, 0xFC, 0xFD, 0xFE, 0xFF):
        raise Fat16Error(f"invalid media descriptor 0x{media:02x}")
    if sectors_per_fat == 0:
        raise Fat16Error("sectors-per-FAT must be nonzero")
    if hidden_sectors != 0:
        raise Fat16Error(f"expected flat image with 0 hidden sectors, got {hidden_sectors}")
    total_sectors = total16 if total16 else total32
    if total_sectors != EXPECTED_TOTAL_SECTORS:
        raise Fat16Error(
            f"expected {EXPECTED_TOTAL_SECTORS} total sectors, got {total_sectors}"
        )

    volume_label = header[0x2B:0x36].rstrip(b" \x00").upper()
    if volume_label != b"VTOYEFI":
        raise Fat16Error(f"expected VTOYEFI volume label, got {volume_label!r}")
    fs_type = header[0x36:0x3E].rstrip(b" \x00").upper()
    if fs_type != b"FAT16":
        raise Fat16Error(f"expected FAT16 filesystem type, got {fs_type!r}")

    root_sectors = (root_entries * 32 + SECTOR_SIZE - 1) // SECTOR_SIZE
    root_size = root_entries * 32
    data_start_sectors = reserved_sectors + fat_count * sectors_per_fat + root_sectors
    if data_start_sectors >= total_sectors:
        raise Fat16Error("FAT metadata leaves no data region in image")
    data_sectors = total_sectors - data_start_sectors
    cluster_count = data_sectors // sectors_per_cluster
    if not FAT16_MIN_CLUSTERS <= cluster_count <= FAT16_MAX_CLUSTERS:
        raise Fat16Error(
            f"cluster count {cluster_count} is outside the FAT16 range"
        )

    fat_offset = reserved_sectors * SECTOR_SIZE
    fat_size = sectors_per_fat * SECTOR_SIZE
    root_offset = fat_offset + fat_count * fat_size
    data_offset = root_offset + root_sectors * SECTOR_SIZE
    cluster_size = sectors_per_cluster * SECTOR_SIZE
    data_end = data_offset + cluster_count * cluster_size
    if data_end != file_size:
        raise Fat16Error(
            f"FAT16 data region ends at {data_end}, expected {file_size}"
        )
    if fat_size < (cluster_count + 2) * 2:
        raise Fat16Error(
            f"FAT size {fat_size} is too small for {cluster_count} clusters"
        )

    return Fat16Layout(
        bytes_per_sector=bytes_per_sector,
        sectors_per_cluster=sectors_per_cluster,
        reserved_sectors=reserved_sectors,
        fat_count=fat_count,
        root_entries=root_entries,
        total_sectors=total_sectors,
        sectors_per_fat=sectors_per_fat,
        media=media,
        fat_offset=fat_offset,
        fat_size=fat_size,
        root_offset=root_offset,
        root_size=root_size,
        data_offset=data_offset,
        cluster_count=cluster_count,
        cluster_size=cluster_size,
    )


def _read_exact(handle: BinaryIO, offset: int, size: int, what: str) -> bytes:
    handle.seek(offset)
    data = handle.read(size)
    if len(data) != size:
        raise Fat16Error(f"truncated {what} at offset {offset}")
    return data


def _validate_entries(layout: Fat16Layout, fat1: bytes) -> tuple[int, ...]:
    entries = struct.unpack_from(f"<{layout.cluster_count + 2}H", fat1, 0)
    fat0 = entries[0]
    if (fat0 & 0xFF) != layout.media or (fat0 & 0xFF00) != 0xFF00:
        raise Fat16Error(f"unexpected first FAT entry 0x{fat0:04x}")
    if entries[1] != 0xFFFF:
        raise Fat16Error(f"unexpected second FAT entry 0x{entries[1]:04x}")

    max_cluster = layout.cluster_count + 1
    for cluster in range(2, max_cluster + 1):
        value = entries[cluster]
        if value == 0:
            continue
        if 2 <= value <= max_cluster:
            continue
        if value == FAT_BAD_CLUSTER or value >= FAT_EOC_MIN:
            continue
        raise Fat16Error(
            f"FAT entry for cluster {cluster} points outside the data region: "
            f"0x{value:04x}"
        )
    return entries


def parse_and_validate(path: Path) -> Fat16State:
    with path.open("rb") as handle:
        file_size = os.fstat(handle.fileno()).st_size
        if file_size != IMAGE_SIZE:
            raise Fat16Error(
                f"expected a 32 MiB image ({IMAGE_SIZE} bytes), got {file_size} bytes"
            )
        header = _read_exact(handle, 0, SECTOR_SIZE, "boot sector")
        layout = _parse_header(header, file_size)
        fat1 = _read_exact(handle, layout.fat_offset, layout.fat_size, "first FAT")
        fat2 = _read_exact(
            handle,
            layout.fat_offset + layout.fat_size,
            layout.fat_size,
            "second FAT",
        )
        if fat1 != fat2:
            raise Fat16Error("FAT copies differ; refusing to modify image")
        entries = _validate_entries(layout, fat1)
    return Fat16State(layout=layout, entries=entries)


def _free_cluster_runs(state: Fat16State) -> list[tuple[int, int]]:
    runs: list[tuple[int, int]] = []
    run_start: int | None = None
    for cluster in range(2, state.layout.cluster_count + 2):
        if state.entries[cluster] == 0:
            if run_start is None:
                run_start = cluster
        elif run_start is not None:
            runs.append((run_start, cluster - run_start))
            run_start = None
    if run_start is not None:
        runs.append((run_start, state.layout.cluster_count + 2 - run_start))
    return runs


def _cluster_offset(layout: Fat16Layout, cluster: int) -> int:
    return layout.data_offset + (cluster - 2) * layout.cluster_size


def check_free_clusters_zero(path: Path) -> Fat16State:
    state = parse_and_validate(path)
    layout = state.layout
    with path.open("rb") as handle:
        for start_cluster, count in _free_cluster_runs(state):
            offset = _cluster_offset(layout, start_cluster)
            total = count * layout.cluster_size
            done = 0
            while done < total:
                size = min(CHUNK_SIZE, total - done)
                chunk = _read_exact(
                    handle, offset + done, size, "free-cluster data"
                )
                if chunk.count(0) != len(chunk):
                    pos = next(i for i, byte in enumerate(chunk) if byte != 0)
                    absolute = offset + done + pos
                    bad_cluster = start_cluster + (done + pos) // layout.cluster_size
                    raise Fat16Error(
                        f"free cluster {bad_cluster} contains non-zero data "
                        f"at byte offset {absolute}"
                    )
                done += size
    return state


def blank_free_clusters(path: Path) -> tuple[int, int]:
    """Zero all unallocated FAT16 data clusters. Returns (clusters, bytes)."""
    state = parse_and_validate(path)
    layout = state.layout
    runs = _free_cluster_runs(state)
    cluster_count = sum(count for _, count in runs)
    bytes_zeroed = cluster_count * layout.cluster_size
    zeros = bytes(min(CHUNK_SIZE, max(1, bytes_zeroed)))
    with path.open("r+b") as handle:
        for start_cluster, count in runs:
            offset = _cluster_offset(layout, start_cluster)
            total = count * layout.cluster_size
            done = 0
            while done < total:
                size = min(CHUNK_SIZE, total - done)
                handle.seek(offset + done)
                written = handle.write(zeros[:size])
                if written != size:
                    raise Fat16Error(
                        f"short write while zeroing cluster data at offset {offset + done}"
                    )
                done += size
        handle.flush()
        os.fsync(handle.fileno())
    return cluster_count, bytes_zeroed


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("check", "blank"))
    parser.add_argument("image", type=Path)
    args = parser.parse_args(argv)
    try:
        if args.command == "check":
            check_free_clusters_zero(args.image)
            print(f"FAT16 free clusters zero OK: {args.image}")
        else:
            clusters, bytes_zeroed = blank_free_clusters(args.image)
            print(
                f"Blanked {clusters} free FAT16 clusters "
                f"({bytes_zeroed} bytes) in {args.image}"
            )
    except (Fat16Error, OSError) as error:
        print(f"FAIL: {args.image}: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
