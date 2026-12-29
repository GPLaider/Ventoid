#!/usr/bin/env python3
"""Offline tests for validating and blanking FAT16 free clusters."""
from __future__ import annotations

import hashlib
import struct
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from fat16_free import (  # noqa: E402
    CHUNK_SIZE,
    IMAGE_SIZE,
    SECTOR_SIZE,
    Fat16Error,
    blank_free_clusters,
    check_free_clusters_zero,
    parse_and_validate,
)

TOTAL_SECTORS = 65536
RESERVED_SECTORS = 1
FATS = 2
ROOT_ENTRIES = 512
SECTORS_PER_FAT = 254
ROOT_SECTORS = 32
DATA_START_SECTORS = RESERVED_SECTORS + FATS * SECTORS_PER_FAT + ROOT_SECTORS
CLUSTER_COUNT = TOTAL_SECTORS - DATA_START_SECTORS
FAT_OFFSET = 512
FAT_SIZE = SECTORS_PER_FAT * SECTOR_SIZE
ROOT_OFFSET = FAT_OFFSET + FATS * FAT_SIZE
DATA_OFFSET = (DATA_START_SECTORS) * SECTOR_SIZE
CLUSTER_SIZE = 512


def cluster_offset(cluster: int) -> int:
    return DATA_OFFSET + (cluster - 2) * CLUSTER_SIZE


def make_boot_sector(
    *,
    label: bytes = b"VTOYEFI    ",
    fs_type: bytes = b"FAT16   ",
    spc: int = 1,
    reserved: int = 1,
    bps: int = 512,
) -> bytes:
    boot = bytearray(SECTOR_SIZE)
    boot[0:3] = b"\xeb\x3c\x90"
    boot[3:11] = b"mkfs.fat"
    struct.pack_into("<H", boot, 0x0B, bps)
    boot[0x0D] = spc
    struct.pack_into("<H", boot, 0x0E, reserved)
    boot[0x10] = FATS
    struct.pack_into("<H", boot, 0x11, ROOT_ENTRIES)
    struct.pack_into("<H", boot, 0x13, 0)
    boot[0x15] = 0xF8
    struct.pack_into("<H", boot, 0x16, SECTORS_PER_FAT)
    struct.pack_into("<H", boot, 0x18, 63)
    struct.pack_into("<H", boot, 0x1A, 255)
    struct.pack_into("<I", boot, 0x1C, 0)
    struct.pack_into("<I", boot, 0x20, TOTAL_SECTORS)
    boot[0x24] = 0x80
    boot[0x25] = 0
    boot[0x26] = 0x29
    struct.pack_into("<I", boot, 0x27, 0x56544F59)
    boot[0x2B:0x36] = label
    boot[0x36:0x3E] = fs_type
    boot[510:512] = b"\x55\xaa"
    return bytes(boot)


def write_image(
    path: Path,
    *,
    fat_entries: dict[int, int] | None = None,
    allocated_data: dict[int, bytes] | None = None,
    free_garbage: dict[int, bytes] | None = None,
    boot: bytes | None = None,
) -> None:
    entries = {5: 6, 6: 0xFFFF, 7: 0xFFFF}
    if fat_entries:
        entries.update(fat_entries)
    fat = bytearray(FAT_SIZE)
    struct.pack_into("<H", fat, 0, 0xFFF8)
    struct.pack_into("<H", fat, 2, 0xFFFF)
    for cluster, value in entries.items():
        struct.pack_into("<H", fat, cluster * 2, value)

    with path.open("wb") as handle:
        handle.truncate(IMAGE_SIZE)
        handle.seek(0)
        handle.write(boot if boot is not None else make_boot_sector())
        handle.seek(FAT_OFFSET)
        handle.write(fat)
        handle.seek(FAT_OFFSET + FAT_SIZE)
        handle.write(fat)
        for cluster, payload in (allocated_data or {}).items():
            handle.seek(cluster_offset(cluster))
            handle.write(payload)
        for cluster, payload in (free_garbage or {}).items():
            handle.seek(cluster_offset(cluster))
            handle.write(payload)


def patch_byte(path: Path, offset: int, value: int) -> None:
    with path.open("r+b") as handle:
        handle.seek(offset)
        handle.write(bytes([value]))


def patch_fat_entry(path: Path, cluster: int, value: int) -> None:
    packed = struct.pack("<H", value)
    with path.open("r+b") as handle:
        for copy in range(FATS):
            handle.seek(FAT_OFFSET + copy * FAT_SIZE + cluster * 2)
            handle.write(packed)


def digest(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(CHUNK_SIZE):
            hasher.update(chunk)
    return hasher.hexdigest()


class Fat16FreeTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.image = Path(self.tmp.name) / "ventoy.disk.img"

    def test_valid_layout_and_zero_free_clusters(self) -> None:
        write_image(self.image, allocated_data={5: b"used"})
        state = check_free_clusters_zero(self.image)
        self.assertEqual(state.layout.cluster_count, CLUSTER_COUNT)
        self.assertEqual(state.layout.data_offset, DATA_OFFSET)

    def test_blank_zeroes_only_free_clusters(self) -> None:
        allocated = {
            5: b"A" * CLUSTER_SIZE,
            6: b"B" * CLUSTER_SIZE,
            7: b"C" * CLUSTER_SIZE,
        }
        last_cluster = CLUSTER_COUNT + 1
        write_image(
            self.image,
            allocated_data=allocated,
            free_garbage={
                2: b"removed-cluster-2" * 10,
                3: b"\xff" * CLUSTER_SIZE,
                last_cluster: b"tail-garbage",
            },
        )
        original_fat = self.image.read_bytes()[FAT_OFFSET : FAT_OFFSET + FAT_SIZE]
        original_fat2 = self.image.read_bytes()[
            FAT_OFFSET + FAT_SIZE : FAT_OFFSET + 2 * FAT_SIZE
        ]

        clusters, bytes_zeroed = blank_free_clusters(self.image)
        self.assertEqual(clusters, CLUSTER_COUNT - 3)
        self.assertEqual(bytes_zeroed, (CLUSTER_COUNT - 3) * CLUSTER_SIZE)

        data = self.image.read_bytes()
        for free_cluster in (2, 3, 4, 8, last_cluster):
            start = cluster_offset(free_cluster)
            self.assertEqual(
                data[start : start + CLUSTER_SIZE],
                b"\x00" * CLUSTER_SIZE,
                f"cluster {free_cluster} was not zeroed",
            )
        for cluster, payload in allocated.items():
            start = cluster_offset(cluster)
            self.assertEqual(data[start : start + CLUSTER_SIZE], payload)
        self.assertEqual(
            data[FAT_OFFSET : FAT_OFFSET + FAT_SIZE], original_fat
        )
        self.assertEqual(
            data[FAT_OFFSET + FAT_SIZE : FAT_OFFSET + 2 * FAT_SIZE],
            original_fat2,
        )
        check_free_clusters_zero(self.image)

    def test_check_rejects_nonzero_free_cluster(self) -> None:
        write_image(
            self.image,
            allocated_data={5: b"used"},
            free_garbage={3: b"\x01"},
        )
        with self.assertRaisesRegex(Fat16Error, "free cluster 3"):
            check_free_clusters_zero(self.image)

    def test_fat_copy_mismatch_fails_before_writing(self) -> None:
        write_image(
            self.image,
            allocated_data={5: b"used"},
            free_garbage={2: b"nonzero"},
        )
        patch_byte(self.image, FAT_OFFSET + FAT_SIZE + 100, 0x7F)
        before = digest(self.image)
        with self.assertRaisesRegex(Fat16Error, "FAT copies differ"):
            blank_free_clusters(self.image)
        self.assertEqual(digest(self.image), before)
        with self.assertRaisesRegex(Fat16Error, "FAT copies differ"):
            check_free_clusters_zero(self.image)

    def test_invalid_fat_entry_fails_without_writing(self) -> None:
        write_image(
            self.image,
            allocated_data={5: b"used"},
            free_garbage={2: b"nonzero"},
        )
        patch_fat_entry(self.image, 10, CLUSTER_COUNT + 2)
        before = digest(self.image)
        with self.assertRaisesRegex(Fat16Error, "cluster 10"):
            blank_free_clusters(self.image)
        self.assertEqual(digest(self.image), before)

    def test_rejects_bad_geometry_and_labels(self) -> None:
        write_image(self.image, allocated_data={5: b"used"})
        base = self.image.read_bytes()

        cases = [
            ("wrong-size", None),
            ("wrong-label", None),
            ("wrong-type", None),
            ("wrong-spc", None),
            ("wrong-bps", None),
            ("wrong-reserved", None),
        ]
        for name, _ in cases:
            with self.subTest(name=name):
                target = Path(self.tmp.name) / f"{name}.img"
                if name == "wrong-size":
                    target.write_bytes(base[: IMAGE_SIZE - SECTOR_SIZE])
                elif name == "wrong-label":
                    target.write_bytes(base)
                    patch_byte(target, 0x2B, ord("X"))
                elif name == "wrong-type":
                    target.write_bytes(base)
                    patch_byte(target, 0x36, ord("3"))
                elif name == "wrong-spc":
                    target.write_bytes(base)
                    patch_byte(target, 0x0D, 2)
                elif name == "wrong-bps":
                    target.write_bytes(base)
                    with target.open("r+b") as handle:
                        handle.seek(0x0B)
                        handle.write(struct.pack("<H", 1024))
                elif name == "wrong-reserved":
                    target.write_bytes(base)
                    patch_byte(target, 0x0E, 2)
                with self.assertRaises(Fat16Error):
                    parse_and_validate(target)

    def test_bad_boot_signature_rejected(self) -> None:
        write_image(self.image, allocated_data={5: b"used"})
        patch_byte(self.image, 511, 0)
        with self.assertRaisesRegex(Fat16Error, "signature"):
            parse_and_validate(self.image)

    def test_cli_check_and_blank(self) -> None:
        script = Path(__file__).resolve().parent / "fat16_free.py"
        write_image(self.image, allocated_data={5: b"used"}, free_garbage={2: b"x"})
        failed = subprocess.run(
            [sys.executable, str(script), "check", str(self.image)],
            check=False,
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(failed.returncode, 0)
        blanked = subprocess.run(
            [sys.executable, str(script), "blank", str(self.image)],
            check=False,
            capture_output=True,
            text=True,
        )
        self.assertEqual(blanked.returncode, 0, blanked.stderr)
        passed = subprocess.run(
            [sys.executable, str(script), "check", str(self.image)],
            check=False,
            capture_output=True,
            text=True,
        )
        self.assertEqual(passed.returncode, 0, passed.stderr)
        self.assertIn("FAT16 free clusters zero OK", passed.stdout)


if __name__ == "__main__":
    unittest.main()
