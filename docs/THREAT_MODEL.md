# Ventoid Threat Model

This document outlines the assets, trust boundaries, key threats, and explicit non-goals for Ventoid (`com.ventoid.app`). For reporting security issues, see [SECURITY.md](../SECURITY.md).

## 1. Security-Critical Assets

- **User data on non-selected or unconfirmed USB drives:** Ventoid performs raw block-level writes over Android USB Host (OTG); writing to an unintended device or without explicit confirmation causes irreversible data loss.
- **Bundled boot payload integrity:** The embedded Ventoy 1.1.19 payload and Secure Boot MOK chain written to the `VTOYEFI` partition must match the source-verified release assets documented in [ASSET_PROVENANCE.md](../ASSET_PROVENANCE.md).
- **Build and release provenance:** Published F-Droid APKs (built from source and signed by F-Droid) and GitHub Release APKs/AABs (signed by the project) must match audited tagged source commits.
- **Local diagnostic privacy:** Diagnostic exports must contain only explicitly inspected device/operation context and bounded recent logs, shared strictly on user action.

## 2. Trust Boundaries

1. **Android USB Host permission boundary:** Ventoid operates without root by requesting per-device Android `UsbManager` permission and targeting only the user-selected USB mass-storage device.
2. **Offline execution boundary:** Ventoid declares no internet permission, includes no ad or telemetry SDKs, and downloads no ISO images or remote binaries at runtime.
3. **Destructive vs. non-destructive operation boundary:** Initial preparation erases and repartitions the selected drive after explicit confirmation showing device identity, capacity, partition scheme, and reserved space; **Update** and **Repair** paths are designed to preserve an existing Ventoy data partition.
4. **Source-to-binary supply chain boundary:** All build inputs, Gradle dependencies, bundled payload checksums, and release workflows are version-controlled, SHA-pinned, and verifiable under [FDROID.md](../FDROID.md) and [ASSET_PROVENANCE.md](../ASSET_PROVENANCE.md).

## 3. Threats and Mitigations

| Threat | Impact | Mitigation |
| --- | --- | --- |
| **Accidental write to wrong drive or unconfirmed erase** | Irreversible loss of user data | Explicit erase confirmation displaying target device model, capacity, partition layout (MBR/GPT), and reserved space before destructive writes; separate non-destructive Update/Repair flow. |
| **32-bit LBA truncation on drives > 2 TiB** | Partition corruption or wrap-around overwrites | Capacity detection via SCSI `READ CAPACITY(16)`, 16-byte read/write CDBs beyond the 32-bit LBA boundary, and GPT layout guidance for > 2 TiB media. |
| **Tampered or inconsistent bundled Ventoy payload** | Corrupted or untrusted EFI boot partition | Checksum-verified Ventoy payload tracked in [ASSET_PROVENANCE.md](../ASSET_PROVENANCE.md); local verification tests and automated CI/F-Droid preflight checks. |
| **Supply-chain compromise in CI or dependencies** | Malicious code or altered release APK/AAB | Commit-SHA-pinned GitHub Actions, `actionlint`, Dependabot, Dependency Review, CodeQL static analysis, OpenSSF Scorecard, and SLSA build provenance attestations on tagged GitHub Releases. |
| **Sensitive data leakage via diagnostics** | Unintended disclosure of host or drive logs | User-initiated **Save report** / **Share report** only, capped at 64 KiB of recent operational logs, with no background crash uploaders. |

## 4. Explicit Non-Goals and Out-of-Scope Threats

- **Confirmed destructive writes:** Data loss on a USB drive that the user intentionally selected and confirmed for preparation.
- **Host Android OS / kernel / OTG hardware defects:** Kernel USB host stack bugs, flaky USB-C hubs, or OEM ROM permission bugs outside Ventoid's codebase.
- **User-supplied ISO contents:** Integrity or security of OS ISO files copied onto the exFAT data partition by the user.
- **Target PC firmware / Secure Boot policy:** BIOS/UEFI firmware quirks or third-party Secure Boot MOK policies on target machines.
