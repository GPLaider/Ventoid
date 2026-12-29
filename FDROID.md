# F-Droid

Ventoid is published on F-Droid:

- https://f-droid.org/packages/com.ventoid.app/

## Packaging in the current source tree

Both image builders omit `common_bootmgr.xz`, `common_bcd.xz` and the associated
optional WinPE fallback, then zero free FAT16 clusters. The checks reject
unexpected GRUB edits, dangling helper references and mismatched EFI hashes.
The published build history remains pinned to its original commits.

## App Summary

- App ID: `com.ventoid.app`
- Module: `app`
- Minimum SDK: 21
- Target SDK: 35
- Build system: Gradle / Kotlin
- Source license: GPL-3.0-only

## Privacy And Network

- No analytics SDK
- No ad SDK
- No account system
- No cloud backend
- No Internet permission
- Logging is local-only and stored in the app-specific files directory

## Sensitive Behavior

Ventoid writes directly to attached USB mass-storage devices. This is the app's primary purpose.

The app:

- enumerates USB mass-storage hardware through Android USB host APIs
- requests device access from the user through Android's standard USB permission flow
- writes raw partition and filesystem structures to the selected drive

## Bundled Assets

The app currently includes boot assets under `app/src/main/assets/`:

- `boot/boot.img`
- `boot/core.img`
- `ventoy/ventoy.disk.img`

These files are documented in `ASSET_PROVENANCE.md` so reviewers can trace their upstream source and licensing basis. For Ventoy 1.1.19 and later, `bash scripts/build-ventoy-source-artifacts.sh` compiles `vtchmod`, the `ventoy/*.cpio` archives, and the five Ventoy-patched GRUB 2.04 target trees from source before `bash scripts/build-ventoy-disk-img.sh` packages `ventoy.disk.img` using `dosfstools`, `mtools`, and `faketime`.

For F-Droid builds, the packaging script defaults to `DEBLOB_FDROID=1`, which removes non-Secure-Boot prebuilt blobs (`imdisk`, `memdisk`, the `7z` directory), replaces truncated ELF `tool/mount.exfat-fuse_*` slices with non-executable compatibility markers so legacy BIOS checks pass, and **retains** the pinned x86_64 Secure Boot chain (Rocky Linux 9.8 signed `BOOTX64.EFI` + `mmx64.efi`, plus Ventoy `fbx64.efi` / `grubx64_real.efi`). Full PE hashes, SBAT, license, and source pins are in `ASSET_PROVENANCE.md`.

## Maintenance Notes

- Keep the F-Droid metadata updated when publishing a new release
- Call out that the app is for advanced users because it performs destructive USB writes
- Keep `ASSET_PROVENANCE.md` in sync whenever bundled Ventoy-derived assets are updated
- Rebuild `ventoy.disk.img` with `bash scripts/build-ventoy-disk-img.sh` when updating the upstream Ventoy baseline
- Keep `app/src/main/assets/ventoy/ventoy.disk.img.sha256` in sync with the generated image
