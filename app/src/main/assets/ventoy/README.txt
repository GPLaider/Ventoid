ventoy.disk.img is a 32 MiB Ventoy EFI partition image based on official Ventoy 1.1.19
(VTOYEFI from ventoy-1.1.19-linux.tar.gz). Non-Secure-Boot prebuilt blobs and the
nonstandard WinPE WIMBOOT fallback are removed, and signed EFI files are unchanged.

Package from the official Ventoy release tree with:

    VENTOY_RELEASE_DIR=/path/to/ventoy-1.1.19 bash scripts/package-official-ventoy-disk-img.sh

The official packaging and F-Droid source builds remove imdisk, memdisk, 7z,
common_bootmgr.xz (Microsoft bootmgr.exe PE metadata 10.0.18362.329), and
common_bcd.xz, then remove only the nonstandard WinPE WIMBOOT fallback from the
staged GRUB config. Both retain the standard Windows ISO path and normal boot
chain, and both zero all unallocated FAT16 clusters with
scripts/fdroid/fat16_free.py to clear bytes left by removed FAT directory entries.
No verified redistribution basis for common_bootmgr.xz or common_bcd.xz was found,
and this is not a legal determination. Upstream config changes require review. No
physical Windows, WinPE, or Secure Boot test has been performed, and this candidate
does not claim that every upstream binary was rebuilt or licence-cleared.

For F-Droid builds, DEBLOB_FDROID=1 is the default for legacy imdisk, 7z, and
memdisk. Both common_bootmgr.xz and common_bcd.xz are always excluded, including
with DEBLOB_FDROID=0. The recipe injects the four pinned x86_64 Secure Boot files
into the pinned Ventoy source tree and runs scripts/build-ventoy-disk-img.sh:

  - BOOTX64.EFI   (Rocky Linux 9.8 signed shim, pin in ASSET_PROVENANCE.md)
  - mmx64.efi     (Rocky Linux 9.8 signed MokManager, pin in ASSET_PROVENANCE.md)
  - fbx64.efi     (Ventoy-signed shim fallback)
  - grubx64_real.efi
  - ENROLL_THIS_KEY_IN_MOKMANAGER.cer

First boot under firmware Secure Boot may require a one-time MOK enrollment of the
Ventoy certificate. Packaging requires python3, mtools mcopy, mdir, mdel, and
mdeltree, plus scripts/fdroid/sanitize_grub.py to edit the staged GRUB config. See
ASSET_PROVENANCE.md for full hashes, SBAT, and license pins.
