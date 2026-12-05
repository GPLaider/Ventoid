# Ventoid 0.4.2

Ventoid 0.4.2 updates the bundled Ventoy payload to **1.1.19**, adds a
searchable boot image list, and includes the Traditional Chinese (Taiwan)
translation contributed by @monarchsofchaos004-gif in PR #26.

## What's changed

- **Ventoy 1.1.19**: Refresh `boot.img`, `core.img`, `ventoy.disk.img`, runtime
  digests, Ventoy-signed fallback/GRUB hashes, and source provenance from the
  checksum-verified official Ventoy 1.1.19 release. Rocky-signed
  `BOOTX64.EFI`, `mmx64.efi`, and the MOK enrollment certificate are unchanged.
  Upstream 1.1.19 fixes the 1.1.18 GRUB2 mode regression (`#3772`, `#3817`),
  Ubuntu Server 22.04/24.04/26.04 storage probing, VentoyPart udev cleanup, and
  NixOS 26.05+ / CoreOS booting. See the
  [upstream release notes](https://github.com/ventoy/Ventoy/releases/tag/v1.1.19).
- **F-Droid source rebuild & BIOS fix**: Compile `vtchmod`, the five
  `ventoy/*.cpio` archives, and all five Ventoy-patched GRUB 2.04 targets from
  source to adapt to Ventoy 1.1.19's `BLOBs Clear` tree, write non-executable
  `tool/mount.exfat-fuse_*` compatibility markers so F-Droid-rebuilt images no
  longer fail legacy BIOS booting with error 4098, and enforce required
  GRUB/cpio/marker checks in build and asset validation scripts.
- **Boot image browser**: After inspecting an exFAT drive, open
  **Browse images** to see image paths and sizes. Search by filename or folder
  path to distinguish images with the same name in different folders. Ventoid
  flags incomplete results when scanning reaches the directory entry or folder
  depth limit.
- **macOS source builds**: Verify the pinned macOS AAPT2 dependency and run the
  Gradle wrapper directly on Unix.

## Install

F-Droid is the recommended install path. [Ventoid on F-Droid](https://f-droid.org/packages/com.ventoid.app/)

GitHub direct downloads are `Ventoid_0.4.2.apk` and `Ventoid_0.4.2.aab`. Update
through the same distribution channel used for your current installation so
Android can verify the signing identity.

## Compatibility

Image inspection uses supported filename extensions on exFAT drives. Boot
compatibility depends on the image and the target computer's firmware.
Preparing a USB drive erases the selected device, so back up its files first.
