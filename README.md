# Ventoid

[![F-Droid](https://img.shields.io/f-droid/v/com.ventoid.app?label=F-Droid)](https://f-droid.org/packages/com.ventoid.app/)
[![GitHub release](https://img.shields.io/github/v/release/GPLaider/Ventoid?label=GitHub%20release)](https://github.com/GPLaider/Ventoid/releases/latest)
[![License: GPL-3.0-only](https://img.shields.io/badge/license-GPL--3.0--only-blue.svg)](LICENSE)
[![Android Verify](https://github.com/GPLaider/Ventoid/actions/workflows/android-verify.yml/badge.svg)](https://github.com/GPLaider/Ventoid/actions/workflows/android-verify.yml)

![Ventoid logo](docs/assets/ventoid-logo.png)

Ventoid turns an Android phone into a practical Ventoy-style USB preparation tool. Plug in a USB drive over OTG, choose a layout, and prepare bootable USB media without needing a working PC. The bundled payload is derived from the checksum-verified Ventoy 1.1.19 release.

It is built for offline Android OTG workflows, released on F-Droid, licensed as `GPL-3.0-only`, and includes no ads, no analytics, and no network dependency for normal use.

- **Trust at a glance:** offline, no root, no `INTERNET` permission, F-Droid source builds (`GPL-3.0-only`), and checksum-verified Ventoy 1.1.19.

See the [latest published release](https://github.com/GPLaider/Ventoid/releases/latest)
and the [changelog](CHANGELOG.md) for changes by version.
Upcoming work and remaining release checks are tracked in the
[roadmap](ROADMAP.md).

| Drive setup and progress | Inspect and update |
| --- | --- |
| ![Drive setup, bundled EFI status, and five-step progress](docs/assets/ventoid-screenshot-drive-setup.png) | ![Read-only inspect and non-destructive update tools](docs/assets/ventoid-screenshot-inspect-update.png) |

## What Ventoid is for

- Emergency repair kits
- Linux installation USBs
- Recovery USB preparation
- Situations where a phone is the only working device
- Users who want a GPL-licensed, offline, ad-free USB preparation tool

## What's new in 1.1.3

[Ventoid 1.1.3](release-notes-v1.1.3.md) checks that the EFI partition on
an MBR drive has the `VTOYEFI` label. Before an update, Ventoid checks
whether other partitions overlap the boot areas it will write. On GPT
drives, it also checks partition bounds and the declared backup location.
If a check fails, back up the drive and inspect its layout before proceeding.
Updating the app leaves existing drives untouched.

The preparation screen selects GPT for the current installation when the
capacity exceeds the MBR limit. The erase dialog shows the actual layout.
Cancelling leaves the saved drive defaults unchanged. A verified installation
or update offers remount guidance and a shortcut to the system file manager.
The summary shows the Ventoy version, partition layout and time of the
last successful preparation. The app also saves the operation type locally.
The offline help covers first boot and MOK enrollment. Review the diagnostic
report before sharing it.

The image packaging scripts now remove the optional WinPE WIMBOOT fallback
and its two helper files, clear free FAT16 clusters and verify all four signed
x86-64 EFI files. The standard Windows ISO path remains in GRUB. Physical
Windows, WinPE, Secure Boot and Android OTG checks are still pending.
See [asset provenance](ASSET_PROVENANCE.md) and the
[offline notices](app/src/main/assets/licenses/SOURCES.txt).

The local-package and update-only experiments have their own debug app IDs.
[Build options and regression checks](docs/DEVELOPMENT_BUILDS.md) describe
how to test them. Default builds keep the bundled offline workflow.

## Quick Start

| Partition scheme | Choose it when |
| --- | --- |
| MBR | Default up to and including 2 TiB. Supports legacy BIOS and UEFI. |
| GPT | Recommended above 2 TiB. Designed for UEFI and includes a BIOS path whose firmware support varies. |

1. Install Ventoid from [F-Droid](https://f-droid.org/packages/com.ventoid.app/) or [GitHub Releases](https://github.com/GPLaider/Ventoid/releases/latest).
2. Connect a USB drive using Android OTG.
3. Open Ventoid and grant USB permission.
4. Select the target USB device carefully.
5. Choose MBR or GPT layout.
6. Start USB preparation.
   Check the device name, capacity, partition scheme, and reserved space in the
   erase confirmation before proceeding. Use Update or Repair to preserve an
   existing Ventoy data partition.
7. After Ventoid prepares the drive, remount it if needed, then copy ISO files to the exFAT data partition with Android Files or another file manager.

Ventoid writes to the selected USB drive. This can erase or overwrite existing data. Back up anything important first.

## What Ventoid is not

- Ventoid is not the official Ventoy Android app.
- Ventoid is an independent GPL-licensed Android project that prepares Ventoy-style USB media.
- It does not require root.
- It does not download ISO files for you.
- It does not guarantee that every phone, USB drive, hub, or firmware will behave the same way.

## Compatibility Notes

- Requires Android USB host / OTG support.
- Requires a USB mass-storage device visible to Android.
- Ventoid 1.0.0 and later use libusboid with Android USB Host SCSI BOT
  LUN 0. Ventoy still requires 512-byte logical sectors, and unsupported drives
  stop before data is written.
- No libusbcommunication native library or libaums dependency is included.
- A drive that rejects SCSI SYNCHRONIZE CACHE is refused before any data is
  written, and the app explains this in its own language.
- Some phones, USB-C hubs, card readers, or flash drives may behave differently.
- Large ISO files require the exFAT data partition.
- Bundled media includes the Ventoy Secure Boot chain; first boot on a Secure Boot PC may require a one-time MOK enrollment of the Ventoy certificate.
- Boot success still depends on the target computer firmware, Secure Boot settings, MOK enrollment, and ISO compatibility.

## Troubleshooting

### No USB device is detected

- Confirm that the Android device supports USB host / OTG mode.
- Reconnect the drive after opening Ventoid and grant the USB permission prompt.
- If the drive disconnects or repeatedly disappears, try a direct OTG adapter, a powered hub, or another USB port or drive.

### Memtest86+ 9.20 (64-bit) shows “No bootable device” under Legacy BIOS

Use **Linux ISO w/ GRUB (64 bits)** from [Memtest86+](https://memtest.org/).
Extract `grub-memtest.iso`, copy it to the data partition and choose **Boot in
normal mode** in Ventoy. Select the first entry in the ISO’s own GRUB menu.
Choosing Ventoy’s GRUB2 mode on the standard ISO did not start Memtest in this test.

The standard 9.20 x86-64 ISO ran under UEFI but failed under QEMU Legacy BIOS
in normal mode on both MBR and GPT, including on official Ventoy 1.1.19.
**Copy ISO** warns about that exact image and still allows the copy.
See [boot checks and image identification](docs/MEMTEST_920_BIOS.md).

### Sharing a diagnostic report

Open **Diagnostics**, review the device details and recent log, then choose
**Save report** or **Share report**. Reports include the app version, Android/phone
model, selected USB device, operation and status, available drive analysis, and
up to 64 KiB of recent log text. Sharing happens only when you choose a target.
The app also includes offline **USB and first-boot help**, including ISO copying
and the bundled Ventoy MOK certificate enrollment path.

### The exFAT data partition is not visible after preparation

Remount or physically reconnect the drive after Ventoid finishes. Android should then expose the exFAT data partition so ISO files can be copied with Android Files or another file manager.

### The drive appears read-only

Ventoid does not enable hardware or operating-system write protection. Check for a physical lock switch, reconnect the drive, and inspect the host operating system's disk attributes before preparing it again.

### A PC reports error 4098 or a missing `ventoy/ventoy.cpio`

This indicates that the expected Ventoy payload is missing from the prepared VTOYEFI partition. Prepare the drive again with the latest Ventoid release without disconnecting it during the write. If the error repeats, include the exact message, phone, OTG adapter or hub, drive model, capacity, and Ventoid log in a [bug report](https://github.com/GPLaider/Ventoid/issues/new?template=bug_report.yml).

### A very large drive fails to prepare

Drives larger than 2TB are supported: Ventoid resolves their capacity with SCSI READ CAPACITY(16) and uses 16-byte read/write commands for sectors past the 32-bit boundary. Choose the GPT layout for these drives, since MBR partition tables cannot describe LBAs beyond 32 bits. If preparation still fails, report the exact drive size, bridge or enclosure model, and error text rather than retrying destructive writes.

Successful and failed hardware combinations can be submitted with the [device compatibility form](https://github.com/GPLaider/Ventoid/issues/new?template=device_compatibility.yml).

## Features

### USB preparation

- Prepare bootable USB media without a PC
- Write directly to USB mass-storage devices over Android OTG
- Inspect a connected drive read-only: detect an existing Ventoy layout, read its
  installed version, and see whether the bundled Ventoy is newer
- Update Ventoy on a prepared drive without erasing it: rewrite only the boot
  files and VTOYEFI payload while the data partition keeps every ISO
- Repair a matching Ventoy version in place; block updates that would downgrade
  a newer installed version
- List images and free space on exFAT data partitions, including warnings for
  images with no written data
- Choose MBR or GPT Ventoy-compatible disk layouts
- Write the Ventoy core image and EFI partition image
- Format the data partition as exFAT for large ISO files

### Safety and transparency

- Ship the Ventoy x86_64 Secure Boot chain (Rocky-signed shim + MOK manager) with pinned provenance
- Verify bundled Secure Boot markers before writing
- Validate reserved space before writing and require successful SCSI cache
  synchronization before the first write. Unsupported drives stop before any
  data write
- Write in logical batches up to 2 MiB with adaptive bounded transfers. Each
  batch writes, syncs, and reads back every byte
- Stop on uncertain writes without automatic retry or rollback
- Compare every intended written region byte for byte after the last batch,
  independently of the batch readback. Earlier checks retain additional samples
- Keep exFAT data untouched during updates and skip reserved sectors 2040 to
  2047 entirely, checking them intact
- Re-analyse the drive after installation
- Show transfer speed and estimated remaining time while writing VTOYEFI
- Keep one USB operation and its progress across screen rotation and app
  switching using a foreground service and progress notification. Notification
  permission can be declined; operations still work. Force-stop, process death,
  and unplugging the drive do not automatically resume a write.
- Lock USB/layout controls during an operation, confirm destructive preparation,
  and detect USB attachment and removal automatically
- Preview, save, or share a diagnostic report with a bounded recent log
- Korean and Chinese UI, with offline USB and first-boot help
- Keep five stable progress rows for the partition table, core image, exFAT data,
  Ventoy EFI, and final checks, with progress shown directly on the install action
- No ads
- No analytics
- No network dependency
- `GPL-3.0-only` source code

Image listing identifies supported filename extensions and does not prove that
an image boots. QEMU checks with the libusboid build reach the Ventoy 1.1.19 menu
under BIOS and UEFI for fresh and updated MBR/GPT layouts, plus CorePure64 BIOS
and Memtest86+ UEFI guest ISO boots. Earlier QEMU checks also covered the
F-Droid source-rebuilt VTOYEFI image with the previous USB engine.
Secure Boot enforcement and physical Android OTG workflows still need separate
verification. Readback, synchronization, and final byte comparison do not
guarantee against later data loss or fake-capacity drives.

The UI and operation-lifetime improvements above are included in
[Ventoid 0.4.1](https://github.com/GPLaider/Ventoid/releases/tag/v0.4.1)
(versionCode 17). F-Droid updates follow its separate review and build schedule.

Ventoid 0.4.2 adds a searchable exFAT image list. Open **Browse images** after
inspecting a drive to see paths, sizes, and any scan limit notice.

Ventoid 1.0.0 integrates the vendored libusboid engine. See
[vendor/libusboid/VENDOR.md](vendor/libusboid/VENDOR.md) for vendored source
provenance and verification commands. Ventoid itself is licensed as
`GPL-3.0-only`; the vendored libusboid is `GPL-3.0-or-later`, and both license
texts ship in the app assets (`GPL-3.0.txt` and `libusboid.txt`).

Ventoid 1.0.1 reduces memory use when opening the app or recreating the screen.
The Secure Boot status check streams the bundled 32 MiB image in 64 KiB chunks,
still verifies its digest, and caches the status in process. USB layout, writes,
and verification are unchanged, and existing USB drives need no reformat or
update for this app fix.

Ventoid 1.0.2 fixes some USB drives that refused the initial reset in 1.0.0 and
1.0.1 with `MASS_STORAGE_RESET result=-1` before any write. On the default USB
BOT alternate setting 0 and LUN 0, Ventoid checks readiness and reads capacity
first. Error recovery, the pre-write cache check, and write verification are
unchanged, and a failed preflight no longer suggests that a partition was
written. The erase-and-install action is clearly labeled, and Ventoy stays at
1.1.19. Update the app, and no reformat is needed for a working drive. For an
existing Ventoy drive, analyze it and use Update, avoid Erase and install, and
back up important data.

Ventoid 1.1.0 adds an in-app **Copy ISO** tab that copies ISO and other bootable
image files to a Ventoy data partition through the Android Storage Access
Framework, with opt-in readback verification and optional expected SHA-256
verification. It also remembers drive setup preferences across app restarts
(#51), reports hexadecimal `VID:PID` identifiers and USB transport details in
Diagnostics, and expands first-boot trust and MBR/GPT guidance. Ventoy stays at
1.1.19.

Ventoid 1.1.1 hardens the **Copy ISO** flow: temporary SAF URI grants
(including destination tree prefix access) stay valid while the background
service runs, failure messages always disclose an uncleaned partial file
locally, and new copy logs plus exported Diagnostics redact ISO filenames,
SAF URIs, and copy status details. Ventoy stays at 1.1.19, and no reformat is
needed for a working drive.

[Ventoid 1.1.2](release-notes-v1.1.2.md) adds a **Copy ISO** warning for the
standard Memtest86+ 9.20 x86-64 ISO and shows small file sizes more clearly.
For Legacy BIOS, use the [GRUB edition](docs/MEMTEST_920_BIOS.md).
The bundled Ventoy version remains 1.1.19. Existing drives need no reformat.

## Install

The recommended install path is F-Droid:

- https://f-droid.org/packages/com.ventoid.app/

GitHub APKs are also attached to tagged releases:

- https://github.com/GPLaider/Ventoid/releases/latest

### GitHub APK signing note

Ventoid 0.1.7 and later GitHub APKs use a new GitHub release signing key. If you installed an older GitHub APK, Android may reject an in-place update. Uninstall the older GitHub APK first, then install the latest release, or switch to the F-Droid build.

F-Droid builds are unaffected because F-Droid builds from source and signs packages with its own repository key.

## Privacy

Ventoid is designed to work offline. It does not include ads, analytics, tracking SDKs, or network-dependent behavior.

## Relationship to Ventoy

Ventoid focuses on Android OTG workflows for preparing Ventoy-style USB media from a phone. Ventoy itself remains the original bootable USB project. This project is independent and aims to provide a clean, GPL-licensed Android implementation for mobile USB preparation.

## Project Info

- Package: `com.ventoid.app`
- Module: `app`
- Minimum Android SDK: 21
- Target Android SDK: 35
- License: `GPL-3.0-only`
- Vendored libusboid provenance: [vendor/libusboid/VENDOR.md](vendor/libusboid/VENDOR.md)

## Key Source Files

- `app/src/main/java/com/ventoid/app/MainActivity.kt`
- `app/src/main/java/com/ventoid/app/install/VentoyInstallCoordinator.kt`
- `app/src/main/java/com/ventoid/app/installer/VentoyInstaller.kt`
- `app/src/main/java/com/ventoid/app/installer/ExFatFormatter.kt`
- `app/src/main/java/com/ventoid/app/usb/UsbMassStorageHelper.kt`

## Bundled Assets

- `app/src/main/assets/boot/boot.img`
- `app/src/main/assets/boot/core.img`
- `app/src/main/assets/ventoy/ventoy.disk.img`

Ventoid keeps these assets in the repository so the Android project can be built and reviewed without downloading extra binary payloads during the app build.

## Build From Source

Ventoid should be verifiable by anyone. You can open the project in Android Studio or build it directly with Gradle from the repository root.

### Android Studio

1. Clone the repository.
2. Open the project in Android Studio.
3. Let Gradle sync and install any missing Android SDK components.
4. Build a debug APK from **Build > Build Bundle(s) / APK(s) > Build APK(s)**, or run the app on a device with USB debugging enabled.

### Command Line

On Windows, run these commands from the repository root:

```powershell
.\gradlew.bat :app:testDebugUnitTest :libusboid-core:test :libusboid-android:testDebugUnitTest
.\gradlew.bat :app:assembleDebug
```

For a release build on Windows:

```powershell
.\gradlew.bat :app:assembleRelease
```

On Linux or macOS:

```bash
./gradlew :app:testDebugUnitTest :libusboid-core:test :libusboid-android:testDebugUnitTest
./gradlew :app:assembleDebug
```

For a release build on Linux or macOS:

```bash
./gradlew :app:assembleRelease
```

Release signing is optional. If no `VENTOID_RELEASE_*` environment variables or Gradle properties are set, Gradle generates an unsigned release APK.

To obtain a signed test build without publishing a release, run the
**GitHub Release APK** workflow manually with `publish` disabled. Leaving
`tag` empty builds the selected branch and retains the signed APK/AAB as a
private Actions artifact for seven days. Tag pushes keep the public release
behavior.

## Release Preflight

Before pushing a new F-Droid metadata update, run the local preflight from the repository root:

```powershell
pwsh -File .\scripts\Test-FdroidPreflight.ps1 -UpdateMetadata
```

The preflight keeps the bundled `fdroiddata/metadata/com.ventoid.app.yml` copy aligned with the current app version, then runs:

- `:app:lintRelease`
- `:app:testDebugUnitTest`
- `:app:assembleRelease`
- `:app:bundleRelease`

GitHub Actions runs Android verification on pushes and pull requests, plus an F-Droid preflight job on `v*` tags and manual dispatches.
