# Changelog

Tagged releases and the entries below distinguish published behavior from changes
available only in a source checkout. GitHub and F-Droid builds use separate
signing identities.

## Unreleased

- Update the Gradle wrapper, Android Gradle plugin and Kotlin compiler. Apply
  dependency constraints to the build plugins, Android Lint and the Android
  test platform. Keep the app's runtime dependencies and SDK levels unchanged.
- Run JVM tests through Gradle's JUnit Platform support and remove the
  separate Android JUnit 5 plugin.

## 1.1.3

- Confirm GPT on drives beyond the MBR capacity limit without changing the
  saved preference. Reject unconfirmed installs and unsupported sector sizes.
- Show remount and file-manager actions after verified writes. Add a local
  preparation summary, error codes, offline startup guides and diagnostic
  context. Keep Save and Share visible while scrolling long reports on
  small screens. Preserve the existing ISO copy grants and redaction.
- Rebuild the Ventoy 1.1.19 image without the optional WinPE WIMBOOT fallback
  and its two helpers. Clear free FAT16 clusters and check the signed EFI chain.
- Include offline component notices and keep dependency metadata in app
  bundles only. Add sparse disk and packaging regression tests.
- Require the VTOYEFI volume label before identifying an MBR drive as Ventoy.
  Check update ranges against other partitions, GPT entries and the declared
  backup location. Preserve partitions in reserved space outside the boot images.
- Add [separate debug apps](docs/DEVELOPMENT_BUILDS.md) for verified local
  package imports and confirmed updates (#64). The standard app bundles
  Ventoy and excludes the archive importer and XZ library.

## 1.1.2

- Warn in Copy ISO when the selected file matches the standard Memtest86+
  9.20 x86-64 ISO that failed in Ventoy normal mode under QEMU Legacy BIOS.
  Recommend the GRUB edition and keep copying available for UEFI users (#60).
- Display small source image sizes in appropriate units in the picker and
  confirmation dialog.

## 1.1.1

- Forward the source read-only grant and destination tree read/write/prefix
  grants separately with the background copy service start and ignore stale
  document-picker inspection results when a newer selection replaces an
  older one. Persistable permissions are still never taken.
- Disclose any uncleaned `.ventoid-part` partial file on every copy failure,
  not only on cancellation or verification failures.
- Omit copy status details from exported Diagnostics and redact legacy 1.1.0
  copy filenames and `content://` URIs from the log tail, and report the
  actual temporary filename created by the document provider.
- Fix the remote F-Droid verifier to drop a committed current-version build
  stanza only from its disposable metadata copy.

## 1.1.0

- Remember the last valid partition scheme and reserved space across app
  restarts as setup preferences only (#51). No USB permission is granted and no
  operation starts on launch.
- Show USB device identifiers as hexadecimal `VID:PID` values and include USB
  transport diagnostics in the shareable report.
- Expand trust and verification information in Help and guide the MBR versus
  GPT choice, including a warning for drives larger than 2 TiB.
- Add an in-app Copy ISO tab that copies ISO and other bootable image files to
  a Ventoy data partition through the Android Storage Access Framework, with
  opt-in readback verification and optional expected SHA-256 verification.
  Picked URIs stay in memory only and persistable permissions are never taken.

## 1.0.2

- Fix some USB drives that refused the initial reset in 1.0.0 and 1.0.1 with
  `MASS_STORAGE_RESET result=-1` before any write. On the default USB BOT
  alternate setting 0 and LUN 0, Ventoid checks readiness and reads capacity
  first.
- Keep SCSI error recovery, the pre-write cache check, and write verification
  unchanged.
- Stop describing a failed preflight as if a partition had been written, and
  label the erase-and-install action clearly.
- Keep Ventoy 1.1.19. Update the app, with no reformat needed for a working
  drive. For an existing Ventoy drive, analyze it and use Update, avoid Erase
  and install, and back up important data.

## 1.0.1

- Reduce memory use when opening the app or recreating the screen.
- Stream the bundled 32 MiB Secure Boot image in 64 KiB chunks for the status
  check, still verify its digest, and cache the status in process so screen
  recreation does not rescan the image.
- Keep USB layout, writes, verification, the bundled Ventoy 1.1.19 payload, and
  libusboid unchanged. Existing USB drives need no reformat or update for this
  app fix.

## 1.0.0

- Integrate libusboid for Android USB Host SCSI BOT LUN 0 access. Ventoy still
  requires 512-byte logical sectors. No libusbcommunication native library or
  libaums dependency is included.
- Require successful SCSI cache synchronization before the first write.
  Unsupported drives stop before data is written.
- Use libusboid's shared `requireCacheSyncSupported()` preflight and explain a
  refused SYNCHRONIZE CACHE in the app language. Nothing is written.
- Write in logical batches up to 2 MiB with adaptive bounded transfers. Each
  batch writes, syncs, and reads back every byte. Stop on uncertain writes
  without automatic retry or rollback.
- After the last batch, independently compare every intended written region
  byte for byte. Earlier checks retain additional existing samples.
- Keep exFAT data untouched during updates and skip reserved sectors 2040 to
  2047 entirely, checking them intact.

## 0.4.2

- Update the bundled Ventoy payload from 1.1.18 to 1.1.19 using the
  checksum-verified official Linux release. Refresh `boot.img`, `core.img`,
  `ventoy.disk.img`, runtime digests, Ventoy-signed fallback/GRUB pins, and
  source provenance while keeping Rocky-signed `BOOTX64.EFI`, `mmx64.efi`, and
  the MOK enrollment certificate unchanged.
- Adapt the F-Droid source-rebuild recipe to Ventoy 1.1.19's `BLOBs Clear` tree
  by compiling `vtchmod`, the five `ventoy/*.cpio` archives, and all five
  Ventoy-patched GRUB 2.04 targets from source (`scripts/build-ventoy-source-artifacts.sh`)
  against checksum-verified GNU GRUB 2.04 (`grub-2.04.tar.xz`).
- Fix legacy BIOS error 4098 on F-Droid-rebuilt VTOYEFI images by writing
  non-executable `tool/mount.exfat-fuse_*` compatibility markers under
  `DEBLOB_FDROID=1`, and enforce required GRUB/cpio/marker checks in
  `scripts/build-ventoy-disk-img.sh` and `scripts/fdroid/check_assets.py`.
- Add a Traditional Chinese (Taiwan) translation of the app interface.
- Browse exFAT boot images by path and size, search by name or folder, and see
  when scan limits leave the results incomplete.
- Restore Gradle wrapper execution on Unix and verify the macOS AAPT2 dependency.

## 0.4.1 — 2026-11-01

- Use the adaptive launcher artwork contributed in PR #21, including themed icons
  and a contrasting background on older Android versions.
- Keep USB work and progress in a connected-device foreground service across
  screen rotation and app switching. Do not replay writes after process death.
- Reserve one operation before requesting permission; reject duplicate service
  starts and lock refresh, drive selection, and layout controls until it ends.
- Read the actual drive capacity before showing an erase confirmation. Bind the
  confirmed request to that connection and capacity, and keep Update/Repair separate.
- Refresh USB connections automatically, invalidate stale analysis, and stop at
  the next I/O boundary after a drive is detached.
- Preview, save, and share diagnostics containing app/phone/drive details, status,
  and a bounded recent log. Share only reports through a private FileProvider.
- Add Korean UI strings and offline ISO-copying, first-boot, and MOK enrollment
  help; translate the new controls for the existing Chinese UI.
- Keep the bundled Ventoy 1.1.18 payload and existing release signing identities.

## 0.4.0 — 2026-10-13

### Bundled Ventoy

- Update from Ventoy 1.1.17 to 1.1.18 using the checksum-verified official Linux
  release. Refresh boot/core images, the VTOYEFI image, runtime asset digests,
  signed EFI pins, source provenance, and the F-Droid source-rebuild recipe.
- Keep the Rocky-signed shim, MOK Manager, and enrollment certificate unchanged;
  refresh Ventoy's signed fallback and GRUB payload from the new release.

### Added

- Read-only USB analysis with Ventoy version detection and comparison against
  the version bundled in Ventoid.
- Ventoy updates that preserve the data partition, partition layout, disk UUID,
  and reserved space. Rewriting the same version repairs the boot files in place.
- Analysis and update tabs below the USB preparation controls.
- exFAT data-partition image listing, free-space reporting, and warnings for
  zero-byte images. The expanded dialog shows up to 100 image names; scans are
  bounded to 4,096 entries and eight directory levels.
- Sampled readback verification of the core and VTOYEFI writes, transfer speed
  and estimated remaining time during the VTOYEFI stage, and read-only analysis
  after installation.
- Preflight validation of reserved space before the first disk write.
- SCSI READ CAPACITY(16), READ(16), and WRITE(16) for large drives. GPT is required
  beyond the MBR addressing limit; logical sectors must still be 512 bytes.

### Fixed

- Patch the GRUB boot pointers for GPT layouts so the BIOS boot path reaches the
  Ventoy menu.
- Reject an update before any disk write when the installed Ventoy version is
  newer than the bundled version. Analysis reports this case separately from a
  matching version, and the update action stays disabled.
- Direct users with an older Ventoy installation to the Update tab, preserving
  ISO files, instead of suggesting destructive preparation.

### Documentation

- Add the F-Droid author name and website, a development roadmap, and explicit
  release-readiness and verification boundaries.

The bundled Ventoy version is **1.1.18** and the app version is **0.4.0**,
versionCode **16**. Released as tag `v0.4.0` (release-source commit
`edb2b2300b8b8d92ade26903b742306d4ed56869`); F-Droid packaging is tracked in
fdroiddata merge request 52385.

## 0.3.3 — 2026-09-02

- Add optional unallocated space at the end of the drive during installation.
- Keep the GPT backup header at the physical end of the disk.
- Reject reserve sizes that leave an undersized exFAT data partition.

See [GitHub releases](https://github.com/GPLaider/Ventoid/releases) and
`fastlane/metadata/android/en-US/changelogs/` for earlier release records.
