#!/usr/bin/env python3
"""Remove the nonstandard WinPE fallback arm from Ventoy's vtoy_wimboot_func.

This helper is shared by the official-image packager and the source-tree build.
It is deliberately fail-closed: the upstream function body must match the known
Ventoy 1.1.19 implementation, otherwise the file is left untouched.
"""
from __future__ import annotations

import argparse
import os
import stat
import sys
import tempfile
from pathlib import Path

# Expected upstream function (trailing whitespace is ignored during matching).
OLD_FUNCTION_LINES = (
    "function vtoy_wimboot_func {",
    '    if [ "$grub_platform" = "pc" ]; then',
    "        set vt_wimkernel=wimboot.x86_64.xz",
    "    else",
    '        if [ "$grub_cpu" = "i386" ]; then',
    "            set vt_wimkernel=wimboot.i386.efi.xz",
    "        else",
    "            set vt_wimkernel=wimboot.x86_64.xz",
    "        fi",
    "    fi",
    "",
    "    if vt_is_standard_winiso (loop); then",
    r'        echo -e "\n==================== VENTOY WIMBOOT ==================\n"',
    "        vtoy_windows_wimboot",
    "    else",
    "        vt_sel_winpe_wim (loop)",
    '        if [ -n "$vtoy_pe_wim_path" ]; then',
    r'            echo -e "\n==================== VENTOY WIMBOOT ==================\n"',
    "",
    "            vt_fs_ignore_case 1",
    '            vt_load_file_to_mem "auto" $vtoy_path/common_bcd.xz vtoy_pe_bcd_mem',
    "",
    "            set vt_sdi_path=0",
    '            for vsdi in "boot/boot.sdi" "2K10/FONTS/boot.sdi" "SSTR/boot.sdi" "ISPE/BOOT.SDI" \\',
    '            "boot/uqi.sdi" "ISYL/boot.sdi" "WEPE/WEPE.SDI" ; do',
    '                if [ -F "(loop)/$vsdi" ]; then',
    "                    set vt_sdi_path=$vsdi",
    "                    break",
    "                fi",
    "            done",
    "",
    '            if [ "$grub_platform" = "pc" ]; then',
    '                vt_load_file_to_mem "auto" $vtoy_path/common_bootmgr.xz vtoy_pe_bootmgr_mem',
    '                vtoy_winpe_wimboot "$vtoy_pe_wim_path" "$vt_sdi_path" 1',
    "            else",
    '                vtoy_winpe_wimboot "$vtoy_pe_wim_path" "$vt_sdi_path" 0',
    "            fi",
    "",
    "            vt_fs_ignore_case 0",
    "        fi",
    "    fi",
    "}",
)

# Replace only the body of the outer `else` (indices 15..39) with this arm.
OUTER_ELSE_INDEX = 14
OUTER_FI_INDEX = 40
NEW_BODY_LINES = (
    '        echo "Ventoy WinPE WIMBOOT fallback is disabled in this build, continuing standard boot."',
    "        sleep 2",
)
NEW_FUNCTION_LINES = (
    OLD_FUNCTION_LINES[: OUTER_ELSE_INDEX + 1]
    + NEW_BODY_LINES
    + OLD_FUNCTION_LINES[OUTER_FI_INDEX:]
)


class GrubSanitizeError(ValueError):
    """Raised when grub.cfg does not contain the expected upstream function."""


def _split_binary_lines(data: bytes) -> list[bytes]:
    lines: list[bytes] = []
    start = 0
    length = len(data)
    while start < length:
        newline = data.find(b"\n", start)
        if newline == -1:
            lines.append(data[start:])
            break
        lines.append(data[start : newline + 1])
        start = newline + 1
    return lines


def _strip_eol(line: bytes) -> bytes:
    if line.endswith(b"\r\n"):
        return line[:-2]
    if line.endswith(b"\n"):
        return line[:-1]
    return line


def _line_eol(line: bytes) -> bytes:
    if line.endswith(b"\r\n"):
        return b"\r\n"
    if line.endswith(b"\n"):
        return b"\n"
    return b""


def _normalized_line(line: bytes) -> bytes:
    return _strip_eol(line).rstrip(b" \t")


def _template_norm(lines: tuple[str, ...]) -> list[bytes]:
    return [line.encode("ascii").rstrip(b" \t") for line in lines]


def sanitize_grub_bytes(data: bytes) -> bytes:
    """Return grub.cfg bytes with only the nonstandard WinPE arm removed."""
    lines = _split_binary_lines(data)
    normalized = [_normalized_line(line) for line in lines]
    function_marker = b"function vtoy_wimboot_func {"
    starts = [i for i, line in enumerate(normalized) if line == function_marker]
    if len(starts) != 1:
        raise GrubSanitizeError(
            f"expected exactly one vtoy_wimboot_func definition, found {len(starts)}"
        )

    start = starts[0]
    end = None
    for idx in range(start + 1, len(lines)):
        if normalized[idx] == b"}":
            end = idx
            break
    if end is None:
        raise GrubSanitizeError("vtoy_wimboot_func definition has no closing brace")

    block = lines[start : end + 1]
    block_norm = normalized[start : end + 1]
    old_norm = _template_norm(OLD_FUNCTION_LINES)
    new_norm = _template_norm(NEW_FUNCTION_LINES)

    if block_norm == old_norm:
        eol = (
            _line_eol(block[OUTER_ELSE_INDEX + 1])
            or _line_eol(block[OUTER_ELSE_INDEX])
            or b"\n"
        )
        replacement_body = [
            line.encode("ascii") + eol for line in NEW_BODY_LINES
        ]
        new_block = (
            block[: OUTER_ELSE_INDEX + 1]
            + replacement_body
            + block[OUTER_FI_INDEX:]
        )
        new_lines = lines[:start] + new_block + lines[end + 1 :]
        return b"".join(new_lines)

    if block_norm == new_norm:
        # Already sanitized; keep the original bytes (including any whitespace).
        return data

    raise GrubSanitizeError(
        "vtoy_wimboot_func did not match the expected upstream Ventoy definition"
    )


def sanitize_grub_file(path: Path) -> bool:
    """Sanitize *path* in place. Return True when the file was modified."""
    original = path.read_bytes()
    sanitized = sanitize_grub_bytes(original)
    if sanitized == original:
        return False

    mode = stat.S_IMODE(path.stat().st_mode)
    fd, tmp_name = tempfile.mkstemp(prefix=".sanitize-grub.", dir=str(path.parent))
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(sanitized)
            handle.flush()
            os.fsync(handle.fileno())
        os.chmod(tmp_name, mode)
        os.replace(tmp_name, path)
    except BaseException:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise
    return True


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("grub_cfg", type=Path)
    args = parser.parse_args(argv)
    try:
        changed = sanitize_grub_file(args.grub_cfg)
    except (GrubSanitizeError, OSError) as error:
        print(f"FAIL: cannot sanitize {args.grub_cfg}: {error}", file=sys.stderr)
        return 1
    state = "Sanitized" if changed else "Already sanitized"
    print(f"{state} {args.grub_cfg}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
