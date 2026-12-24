# Ventoid 1.0.0

Ventoid 1.0.0 replaces its USB storage layer with **libusboid**, the in-house Kotlin Bulk-Only Transport / SCSI engine shared with [Rufid](https://github.com/GPLaider/rufid). The libaums dependency and the native `libusbcommunication` library are gone, and every byte written is now checked.

## What's changed

- **In-house USB engine**: Ventoid talks to USB drives through Android USB Host SCSI BOT on LUN 0 using the vendored [libusboid](vendor/libusboid/) (GPL-3.0-or-later). No libaums, no native libusb library, no root.
- **Verified writes**: data is written in logical batches up to 2 MiB; each batch is synchronized and read back byte-for-byte. After the last batch, the whole intended written region is compared again in an independent pass.
- **Safer cache handling**: a drive that rejects SCSI `SYNCHRONIZE CACHE` is refused before any data is written, with an explanation in the app language (English, Korean, Simplified and Traditional Chinese). Nothing is written in that case.
- **Safer updates**: non-destructive updates leave the exFAT data partition untouched and skip the reserved sectors 2040–2047 entirely, checking them intact.
- **No silent retries**: an uncertain write stops the operation; Ventoid never replays ambiguous data automatically.
- **Stronger checks**: 16-byte SCSI commands for drives larger than 2 TiB, 4K-sector drives rejected before writing, and strict CSW validation with BOT reset recovery.

## Behaviour and compatibility notes

- Ventoy still requires 512-byte logical sectors.
- An installation performs more reads than 0.4.2 because every batch and the final region are verified. On a virtual USB the median preparation time changed from 0.741 s to 0.855 s (+114 ms); real USB drives will take longer than the old sample-only verification, which is the trade-off for full verification.
- There is no rollback: preparing a USB drive erases it, and a failed write leaves the drive partially written.

## Install

F-Droid is the recommended install path. [Ventoid on F-Droid](https://f-droid.org/packages/com.ventoid.app/)

GitHub direct downloads are `Ventoid_1.0.0.apk` and `Ventoid_1.0.0.aab`. Update through the same distribution channel used for your current installation so Android can verify the signing identity.

## Validation scope

- Unit and integration tests: 536 passing (app and vendored libusboid modules), Android UI tests: 7 passing, release lint clean.
- Android API 36 emulator with a 128 MiB virtual USB drive: fresh MBR install matches Ventoid 0.4.2 output byte-for-byte, 4K-sector drives are rejected, and 1.1.18 → 1.1.19 updates keep the data partition, disk UUID, reserved sectors, and EFI payload intact.
- QEMU: the libusboid build reaches the Ventoy 1.1.19 menu under BIOS and UEFI for fresh and updated MBR/GPT layouts, and boots CorePure64 (BIOS) and Memtest86+ (UEFI) guest ISOs.
- Physical Android OTG devices, Secure Boot enforcement, and long-term media durability still need separate verification.
