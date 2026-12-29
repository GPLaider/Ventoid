#!/usr/bin/env python3
"""Offline tests for sanitizing vtoy_wimboot_func in grub.cfg."""
from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from sanitize_grub import (  # noqa: E402
    GrubSanitizeError,
    sanitize_grub_bytes,
    sanitize_grub_file,
)

UPSTREAM_FUNCTION = (
    "function vtoy_wimboot_func {\n"
    '    if [ "$grub_platform" = "pc" ]; then\n'
    "        set vt_wimkernel=wimboot.x86_64.xz        \n"
    "    else\n"
    '        if [ "$grub_cpu" = "i386" ]; then\n'
    "            set vt_wimkernel=wimboot.i386.efi.xz\n"
    "        else\n"
    "            set vt_wimkernel=wimboot.x86_64.xz\n"
    "        fi\n"
    "    fi\n"
    "\n"
    "    if vt_is_standard_winiso (loop); then\n"
    '        echo -e "\\n==================== VENTOY WIMBOOT ==================\\n"\n'
    "        vtoy_windows_wimboot\n"
    "    else\n"
    "        vt_sel_winpe_wim (loop)\n"
    '        if [ -n "$vtoy_pe_wim_path" ]; then            \n'
    '            echo -e "\\n==================== VENTOY WIMBOOT ==================\\n"\n'
    "            \n"
    "            vt_fs_ignore_case 1\n"
    '            vt_load_file_to_mem "auto" $vtoy_path/common_bcd.xz vtoy_pe_bcd_mem\n'
    "            \n"
    "            set vt_sdi_path=0\n"
    '            for vsdi in "boot/boot.sdi" "2K10/FONTS/boot.sdi" "SSTR/boot.sdi" "ISPE/BOOT.SDI" \\\n'
    '            "boot/uqi.sdi" "ISYL/boot.sdi" "WEPE/WEPE.SDI" ; do\n'
    '                if [ -F "(loop)/$vsdi" ]; then\n'
    "                    set vt_sdi_path=$vsdi\n"
    "                    break\n"
    "                fi\n"
    "            done\n"
    "            \n"
    '            if [ "$grub_platform" = "pc" ]; then\n'
    '                vt_load_file_to_mem "auto" $vtoy_path/common_bootmgr.xz vtoy_pe_bootmgr_mem\n'
    '                vtoy_winpe_wimboot "$vtoy_pe_wim_path" "$vt_sdi_path" 1\n'
    "            else\n"
    '                vtoy_winpe_wimboot "$vtoy_pe_wim_path" "$vt_sdi_path" 0\n'
    "            fi\n"
    "            \n"
    "            vt_fs_ignore_case 0\n"
    "        fi\n"
    "    fi\n"
    "}\n"
)

PREFIX = b"# upstream prelude\r\nset vtoy=1\n"
SUFFIX = b"\n# trailing content\nset untouched=yes\n"


class SanitizeGrubTests(unittest.TestCase):
    def test_sanitizes_only_nested_winpe_arm_lf(self) -> None:
        original = PREFIX + UPSTREAM_FUNCTION.encode("ascii") + SUFFIX
        result = sanitize_grub_bytes(original)

        self.assertTrue(result.startswith(PREFIX))
        self.assertTrue(result.endswith(SUFFIX))
        self.assertIn(
            b"set vt_wimkernel=wimboot.x86_64.xz        \n", result
        )
        self.assertIn(b"    if vt_is_standard_winiso (loop); then\n", result)
        self.assertIn(b"        vtoy_windows_wimboot\n", result)
        self.assertIn(
            b'        echo "Ventoy WinPE WIMBOOT fallback is disabled in this build, '
            b'continuing standard boot."\n',
            result,
        )
        self.assertIn(b"        sleep 2\n", result)
        for removed in (
            b"common_bcd",
            b"common_bootmgr",
            b"vt_sel_winpe_wim",
            b"vtoy_winpe_wimboot",
        ):
            self.assertNotIn(removed, result)
        self.assertEqual(result.count(b"vtoy_windows_wimboot"), 1)
        self.assertTrue(result.endswith(b"    fi\n}\n" + SUFFIX))

    def test_preserves_crlf_line_endings(self) -> None:
        crlf_function = UPSTREAM_FUNCTION.replace("\n", "\r\n").encode("ascii")
        crlf_prefix = PREFIX.replace(b"\n", b"\r\n")
        crlf_suffix = SUFFIX.replace(b"\n", b"\r\n")
        original = crlf_prefix + crlf_function + crlf_suffix
        result = sanitize_grub_bytes(original)

        self.assertNotIn(b"\n", result.replace(b"\r\n", b""))
        self.assertTrue(result.startswith(crlf_prefix))
        self.assertTrue(result.endswith(crlf_suffix))
        self.assertIn(b"        sleep 2\r\n", result)
        self.assertNotIn(b"common_bootmgr", result)
        self.assertNotIn(b"common_bcd", result)

    def test_idempotent(self) -> None:
        original = PREFIX + UPSTREAM_FUNCTION.encode("ascii") + SUFFIX
        once = sanitize_grub_bytes(original)
        twice = sanitize_grub_bytes(once)
        self.assertEqual(once, twice)

    def test_fails_closed_on_standard_arm_drift(self) -> None:
        drifted = UPSTREAM_FUNCTION.replace(
            "        vtoy_windows_wimboot\n",
            "        vtoy_windows_wimboot --unexpected\n",
        )
        with self.assertRaises(GrubSanitizeError):
            sanitize_grub_bytes(b"# head\n" + drifted.encode("ascii"))

    def test_fails_closed_on_removed_arm_drift(self) -> None:
        drifted = UPSTREAM_FUNCTION.replace(
            "                vtoy_winpe_wimboot \"$vtoy_pe_wim_path\" \"$vt_sdi_path\" 1\n",
            "                vtoy_winpe_wimboot \"$vtoy_pe_wim_path\" \"$vt_sdi_path\" 9\n",
        )
        with self.assertRaises(GrubSanitizeError):
            sanitize_grub_bytes(drifted.encode("ascii"))

    def test_fails_on_missing_or_duplicate_function(self) -> None:
        with self.assertRaises(GrubSanitizeError):
            sanitize_grub_bytes(b"# no wimboot function here\n")
        twice = (UPSTREAM_FUNCTION + "\n" + UPSTREAM_FUNCTION).encode("ascii")
        with self.assertRaises(GrubSanitizeError):
            sanitize_grub_bytes(twice)

    def test_fails_on_missing_closing_brace(self) -> None:
        broken = UPSTREAM_FUNCTION.rsplit("}\n", 1)[0]
        with self.assertRaises(GrubSanitizeError):
            sanitize_grub_bytes(broken.encode("ascii"))

    def test_file_helper_does_not_modify_drifted_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "grub.cfg"
            drifted = (
                UPSTREAM_FUNCTION.replace("vtoy_windows_wimboot", "drifted")
                .encode("ascii")
            )
            path.write_bytes(drifted)
            with self.assertRaises(GrubSanitizeError):
                sanitize_grub_file(path)
            self.assertEqual(path.read_bytes(), drifted)

    def test_file_helper_cli(self) -> None:
        script = Path(__file__).resolve().parent / "sanitize_grub.py"
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "grub.cfg"
            path.write_bytes((PREFIX + UPSTREAM_FUNCTION.encode("ascii") + SUFFIX))
            result = subprocess.run(
                [sys.executable, str(script), str(path)],
                check=False,
                capture_output=True,
                text=True,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertNotIn(b"common_bootmgr", path.read_bytes())
            self.assertIn(b"sleep 2", path.read_bytes())


if __name__ == "__main__":
    unittest.main()
