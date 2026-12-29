# Ventoid development roadmap

Updated 2026-12-30. This roadmap covers development and release verification.
See [CHANGELOG.md](CHANGELOG.md) for implemented changes and
[RECOVERY-HANDOFF.md](RECOVERY-HANDOFF.md) for historical verification evidence.

## Current baseline

| Item | State |
| --- | --- |
| Latest published Ventoid release | [GitHub Releases](https://github.com/GPLaider/Ventoid/releases/latest) |
| App version in this checkout | 1.1.3, versionCode 25, tag `v1.1.3` |
| Bundled Ventoy | 1.1.19 |
| Latest upstream release checked | [Ventoy 1.1.19](https://github.com/ventoy/Ventoy/releases/tag/v1.1.19), published 2026-12-04 |
| Next app release target | Physical OTG validation, Windows ISO boot and WinPE boot checks |

Released features include drive inspection, non-destructive
updates, ISO listing and free-space analysis, large-drive support, sampled
readback verification, transfer estimates, reserved-space validation, GPT
BIOS boot repair, drive setup persistence, hex USB transport diagnostics,
trust/setup guidance, and in-app SAF ISO copying. Updates now reject newer
installed versions before writing.

Version 1.1.2 adds [Memtest86+ 9.20 BIOS guidance](docs/MEMTEST_920_BIOS.md).
Physical firmware and OTG checks remain open. A slow document provider can
delay selection while the app identifies a matching-size file. A follow-up
could let users cancel that check while preserving the warning before copying.

## 1.1.3 verification

- [x] Check fresh installs, updates and repairs on MBR and GPT disk images.
  Verify that conflicts with the boot areas stop updates before writing
  and that partitions in reserved space outside those areas are preserved.
- [x] Check the rebuilt Ventoy 1.1.19 payload and signed EFI files. Boot the
  menu under QEMU with SeaBIOS and OVMF. The Memtest86+ 9.20 GRUB edition
  reached its test screen on both. The standard x86-64 edition still failed
  in normal mode under SeaBIOS.
- [ ] Check the remount and file-manager actions on physical Android OTG
  hardware after both an installation and a data-preserving update.
- [ ] Exercise the standard Windows ISO path and WinPE on physical systems
  after the packaging cleanup. Record Secure Boot and MOK status separately.
- [ ] Check the [debug trials](docs/DEVELOPMENT_BUILDS.md) with a physical
  drive, including package replacement and a disconnect before confirmation.

## 1.1.0 roadmap tracks

Updated: 2026-12-27. All three prioritized tracks for 1.1.0 are implemented in
this release (with physical OTG hardware matrix execution remaining open until
run on real drives).

| Priority | Track | Scope and acceptance |
| --- | --- | --- |
| P0 | Physical OTG validation & USB diagnostics | Complete the physical OTG matrix in [docs/OTG_VALIDATION_MATRIX.md](docs/OTG_VALIDATION_MATRIX.md): M1 `MASS_STORAGE_RESET`-refusing drive regression, M2 standard USB-A + OTG dongle MBR/UEFI/BIOS boot, M3 native USB-C/hub GPT with restart persistence and non-destructive update, and M4 disconnect/cache-sync-unsupported negative checks. Show lowercase 4-digit hex VID:PID in device names, record non-sensitive `USB transport:` open/cache-sync diagnostics in the log and diagnostics report, and collect read-only evidence with `scripts/collect-otg-verification.sh`. Acceptance: physical runs recorded per the matrix without overstating evidence; emulator and QEMU results remain separate. |
| P1 | Trust transparency & beginner setup UX | Explain in-app why USB permission is requested, that normal use is offline, root-free, ad-free, and analytics-free, and what the bundled payload provenance and checksums mean. Add beginner setup guidance for OTG adapters/hubs, drive selection, and safe update versus erase. Acceptance: UI/help copy preserves existing privacy and evidence boundaries and introduces no network requirement. |
| P2 | In-app SAF ISO copying with optional SHA-256 verification | Copy an ISO from Android's document provider (SAF) to the Ventoy exFAT data partition with free-space checks, interruption handling, completion verification, and optional streamed SHA-256 comparison against a user-supplied reference. Acceptance: disk-boundary and interruption tests added; existing ISO listing and offline behavior preserved. |

## Release verification and remaining checks

- [x] Track implemented changes and tagged releases in the changelog.
- [x] Preserve the published F-Droid build history and release signing identities.
- [x] Guard against downgrading a newer Ventoy installation and identify
  same-version repair in the UI.
- [x] Validate and package Ventoy 1.1.18. Refresh asset hashes, source provenance,
  the Ventoy-signed fallback/GRUB pins, and the F-Droid source-rebuild template
  together. The Rocky shim/MOK Manager and enrollment certificate are unchanged.
- [x] Repeat the Android checks and image boot checks after the bundled-asset
  update: all 118 tests passed and eight BIOS/UEFI menu checks passed.
- [ ] Exercise installation and update on a physical Android OTG setup, including
  data preservation and the analysis/update UI. Track the required cases and
  evidence rules in [docs/OTG_VALIDATION_MATRIX.md](docs/OTG_VALIDATION_MATRIX.md).
- [ ] Verify a supported ISO guest boot under BIOS and UEFI. Record Secure Boot
  results separately, including whether MOK enrollment was required.
- [x] Assign app version 0.4.0/versionCode 16, write its store changelog, and
  prepare the append-only F-Droid recipe. The final stanza is appended in a
  separate metadata commit after committing the release sources.
- [x] Release 0.4.1/versionCode 17 with retained USB work, confirmation,
  diagnostics, Korean UI, offline help, and the contributed adaptive icon.
- [x] Pass 126 unit tests, release lint, APK/AAB builds, and six UI/lifecycle/export
  checks on Android 15 and 16 emulators. Four QEMU output-fixture tests are
  skipped in the normal Android run; the bundled firmware is unchanged.
- [x] Validate and package Ventoy 1.1.19 for 0.4.2, adapt the F-Droid rebuild
  recipe to Ventoy 1.1.19's `BLOBs Clear` tree (`vtchmod`, `cpio`, and five
  GRUB 2.04 targets built from source in Debian 12 bookworm), fix legacy BIOS
  error 4098 on F-Droid-rebuilt VTOYEFI images, and verify BIOS/UEFI menus and
  guest ISO boots (CorePure64 BIOS, Memtest86+ UEFI) for both the bundled and
  F-Droid-rebuilt images.

Ventoy 1.1.19 upstream changes include fixing the 1.1.18 GRUB2 mode regression
(`#3772`, `#3817`), Ubuntu Server 22.04/24.04/26.04 storage probing (`#3810`),
`Ventoy2Disk.sh` data sync (`#3806`), VentoyPart udev rules cleanup, NixOS
26.05+ (`#3813`), latest CoreOS (`#3797`), and Plugson conf-replace checks
(`#3793`). These are upstream claims until the corresponding Ventoid workflow
is verified.

## Feature backlog

Version 0.4.1 implements retained foreground USB work, duplicate-operation
guards, erase confirmation, hotplug handling, diagnostics export, Korean UI, and
offline first-boot help. Android emulator lifecycle checks use a synthetic USB
target; they establish UI/state retention rather than physical OTG behavior.

| Priority | Feature | Acceptance target |
| --- | --- | --- |
| P2 | Optional full readback and ISO checksums | Verify the actual written regions and compare a streamed ISO SHA-256 against a supplied reference; handle cancellation and progress. |
| P2 | Boot-region backup and recovery | Save the relevant boot regions before updating and restore only after matching the drive identity and partition layout. |
| P2 | In-app ISO copying | Start with USB volumes exposed through Android's document provider; check space, handle interrupted copies, and verify completion. |
| P2 | Android toolchain maintenance | Review SDK and runtime updates separately. Recheck the [tooling constraints](docs/DEVELOPMENT_BUILDS.md#build-tool-updates) when upgrading AGP and retest older Android/OTG devices. |
| P3 | Ventoy configuration editor | Validate and preview `ventoy.json` for menu aliases, default selection, and timeout before saving. |

Normal use must remain offline, root-free, ad-free, and free of analytics. Any
filesystem-writing addition needs explicit disk-boundary and interruption tests.

## Evidence boundaries

The 2026-12-05 Ventoy 1.1.19 update checks for 0.4.2 passed Android release
lint, APK/AAB builds, all 130 local unit tests (including four QEMU disk-image
generation fixtures using the actual prior 1.1.18 assets for MBR/GPT upgrades
and verifying the 2 KiB data-partition marker), automation checks, and seven
Android 15 emulator UI/lifecycle checks. QEMU 11.1.3 with SeaBIOS and OVMF
reached the visible Ventoy **1.1.19** menu for all eight combinations (fresh
and 1.1.18→1.1.19 upgraded, MBR and GPT, BIOS and UEFI) and booted CorePure64
16.2 to a shell under BIOS and Memtest86+ 9.00 under UEFI. In a clean Debian 12
bookworm (`linux/amd64`) container matching the F-Droid build environment,
`scripts/build-ventoy-source-artifacts.sh` + `scripts/build-ventoy-disk-img.sh`
rebuilt the complete 32 MiB FAT16 VTOYEFI image from `Ventoy@v1.1.19` + GNU
GRUB 2.04 (`grub-2.04.tar.xz`) with the four verified official x86_64 Secure
Boot EFI files (SHA-256
`a42b2cd5ae089306be682da89567c2d2bade288eeefe326081e81e6a46eb101d`); that
F-Droid-rebuilt image passed `scripts/fdroid/check_assets.py` and booted both
CorePure64 16.2 (BIOS) and Memtest86+ 9.00 (UEFI) in QEMU without error 4098.
OVMF was used without Secure Boot enforcement; physical Android OTG writes and
hardware Secure Boot MOK enrollment remain unverified.

The 2026-11-01 0.4.1 checks passed release lint, APK/AAB builds, 126 unit tests,
and six emulator UI tests covering rotation, operation locking, confirmation,
Korean help, diagnostics sharing/saving, and rejected service starts. Four unit
tests that generate QEMU image fixtures were skipped. Android 16 was checked
locally, and Android 15 was checked in CI. UI tests use a synthetic USB target;
no physical drive was written. The signed release APK retains the existing
GitHub signing identity. See [release PR #22](https://github.com/GPLaider/Ventoid/pull/22).

The 2026-10-12 Ventoy 1.1.18 update checks passed Android release lint, unit tests,
and APK/AAB builds. All 118 unit tests passed, with no skips, failures, or errors.
QEMU image generation used the actual previous 1.1.17 boot/core/EFI assets;
MBR/GPT upgrades reported the previous and target versions and preserved a
2 KiB data-partition marker. Other regression tests reject newer installations
before writing. Lint reports no errors and 28 warnings, including SDK/dependency
update suggestions and UI/resource debt.

QEMU 5.2 with SeaBIOS and OVMF reached the visible Ventoy **1.1.18** menu for all
eight combinations: fresh installation and 1.1.17 upgrade, MBR and GPT, BIOS and
UEFI. The images contain no ISO. OVMF was used without Secure Boot enforcement.
Screenshots were checked for nonblank pixels and then visually inspected for
the version, firmware mode, and menu. See
[update PR #20](https://github.com/GPLaider/Ventoid/pull/20) for CI status.

Automation checks passed, including append-only/idempotent F-Droid metadata
generation, EFI pins, asset validation, and the upstream updater dry run. A
FAT16 image was also packaged from the pinned 1.1.18 `INSTALL` source tree with
the four verified official EFI files; its SHA-256 was
`728cb2eb9bd0ece50549f4bc045a088ff0163af415dda7a31d68e6b8c127cd5d`.
The rebuilt image passed the asset contract and forbidden-payload checks.
Local cleanup was deferred to the host cleanup harness, with the same payload
exclusions applied during copying. This was a source-packaging check, not a full
fdroidserver build or a boot check of the rebuilt image.

The 2026-09-29 local reports contain 115 unit tests: 111 passed, four skipped
because QEMU image output paths were not supplied. Historical QEMU runs reached
the Ventoy BIOS menu for MBR/GPT installation and update images.

Those results do not establish an ISO guest boot, Secure Boot success, or
physical OTG behavior. ISO counts use supported filename extensions, not a
guarantee that each image boots. exFAT analysis is bounded and does not currently
list files from NTFS data partitions. No physical USB drive was written during
these checks.
