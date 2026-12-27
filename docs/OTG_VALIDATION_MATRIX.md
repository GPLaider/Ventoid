# Physical OTG validation matrix

Updated: 2026-12-27. Target release: Ventoid 1.1.0.

This matrix tracks the physical Android OTG checks that emulator UI tests and
QEMU disk-image fixtures cannot establish. A case counts as verified only when
it is run on a physical phone with a physical USB drive over OTG and the
evidence listed below is recorded. Emulator, synthetic USB, and QEMU results
must be labeled as such and kept separate from physical OTG results.

Related references:

- [ROADMAP.md](../ROADMAP.md) — 1.1.0 tracks and existing evidence boundaries.
- [scripts/collect-otg-verification.sh](../scripts/collect-otg-verification.sh)
  — read-only adb collector for the device build properties and app log.
- Diagnostics report in the app (USB transport summary and log tail).

## Required setup record for every run

Record these items with each case; the collector script fills in the build and
log fields, while the physical setup is entered manually:

| Field | Example |
| --- | --- |
| Phone model and Android build | `Pixel 7, Android 15 (API 35)` |
| Ventoid build | `versionName`, `versionCode`, git commit |
| OTG adapter / hub | direct USB-C adapter or powered hub model |
| Drive model, capacity, bus type | e.g. `SanDisk Ultra Fit 32 GB USB-A` |
| Drive VID:PID (hex) | `0781:5583` (as shown in the app and `USB transport:` diagnostics line) |
| USB interface / alt setting | `iface=0 alt=0` from the diagnostics report |
| `probeBeforeReset` | `true` for the current production open config |
| Mounted filesystem and contents | exFAT data partition state and whether it held test data |
| Result | `PASS`, `FAIL`, or `NOT RUN` |
| Evidence | pulled log path, diagnostics report, photos/video of boot screens |

## Validation cases

### M1 — `MASS_STORAGE_RESET`-refusing drive regression

Purpose: confirm the 1.0.2 fix for drives that refuse the initial class reset
with `MASS_STORAGE_RESET result=-1` continues to work on hardware.

Setup: a drive known to reject `MASS_STORAGE_RESET` (or one that reproduces
the failure under strict reset), connected via the chosen OTG adapter/hub.

Steps:

1. Launch Ventoid 1.1.0, refresh the drive list, and confirm the drive shows
   `<product> (VID:PID xxxx:yyyy)` with lowercase 4-digit hex IDs.
2. Run **Analyze** (read-only). Confirm it completes without issuing a reset.
3. Record the diagnostics report; `USB transport:` must show the hex VID:PID,
   `iface`/`alt`, `pktIn`/`pktOut`, and `probeBeforeReset=true`.
4. Perform a non-destructive update or a fresh install on the test drive, then
   re-analyze.

Expected: opening and analysis succeed without `MASS_STORAGE_RESET result=-1`
before any write; the log shows the probe-first path and the structured
`USB transport:` line; no error before data is written.

Record: pulled `ventoy_install_log.txt`, diagnostics report, whether the drive
was previously a Ventoy drive or empty, and the post-operation analysis result.

### M2 — Standard USB-A drive through an OTG dongle: MBR/UEFI/BIOS boot

Purpose: verify a common USB-A flash drive attached through a USB-C OTG dongle
produces a bootable Ventoy drive on real hardware.

Steps:

1. Prepare the drive with Ventoid 1.1.0 using the **MBR** layout (erase and
   install on a disposable drive or one with backed-up data).
2. Copy at least one supported ISO onto the exFAT data partition from a PC.
3. Boot a separate PC from the drive:
   - UEFI mode: confirm the Ventoy menu and boot the ISO to a guest OS or
     installer prompt.
   - Legacy BIOS mode: confirm the Ventoy menu and boot the ISO.
   - Record Secure Boot state separately; if MOK enrollment was needed, note
     the exact prompt and result.
4. Record the diagnostics report and log for the preparation session.

Expected: the drive boots to the Ventoy menu under BIOS and UEFI; the selected
ISO reaches a guest boot screen (or a documented target-specific failure
state). MBR layout is reported in the app analysis.

Record: firmware mode(s), Secure Boot setting and MOK result, phone/dongle/
drive identity, and boot-screen evidence. Do not record a boot as passed from
QEMU screenshots alone.

### M3 — Native USB-C drive or hub: GPT, restart persistence, non-destructive update

Purpose: verify a large or native USB-C/hub setup with GPT layout, persistence
across Android restarts, and data-preserving updates.

Steps:

1. Connect the drive directly or through a powered hub; prepare with the
   **GPT** layout (required above the MBR addressing limit; 512-byte logical
   sectors only).
2. Power-cycle or restart the phone, reconnect the drive, and confirm Ventoid
   re-discovers it with the same hex VID:PID and reports the installed Ventoy
   version.
3. Add a marker file (and optionally a small supported ISO) on the exFAT data
   partition.
4. With the same Ventoy version, run **Analyze**, then **Update** (not erase
   and install). Confirm the marker file and partition layout remain intact.
5. Boot the drive under UEFI and, if applicable, BIOS; record Secure Boot/MOK
   results separately.
6. Record the diagnostics report including `cacheSync=` outcome and the
   `USB capacity:` line.

Expected: GPT layout is detected, the drive survives a restart, update preserves
the data partition contents and layout, and the boot result matches the
recorded firmware mode.

Record: drive capacity, GPT/MBR analysis, marker-file before/after evidence,
restart step result, and update log excerpt.

### M4 — Disconnect and cache-sync-unsupported negative checks

Purpose: verify failures stop before or during writes without false success,
and that unsupported cache-sync drives are rejected before any data is written.

Negative check A — cache-sync unsupported drive:

1. Use a drive that rejects `SYNCHRONIZE CACHE` (or a known-unsupported test
   unit), or reproduce the condition with a test fixture where hardware is not
   available; label synthetic evidence as synthetic.
2. Attempt an install or update.
3. Expected: the operation fails before the first write with the localized
   cache-sync explanation; the `USB transport:` line shows
   `cacheSync=unsupported` (or `failed:<class>` for a transport error); the
   drive's existing data is unchanged.

Negative check B — disconnect during operation:

1. Start an operation that writes (on a disposable drive or with data backed
   up).
2. Physically disconnect the drive mid-operation.
3. Expected: Ventoid stops at the next I/O boundary, reports disconnection,
   does not replay writes automatically, and the log records the failure.
4. Reconnect and analyze; record the actual on-drive state without claiming
   rollback.

Record: log excerpt including `cacheSync=` outcome, whether any write command
was attempted for the unsupported case, disconnect timing relative to progress,
and the observed post-disconnect drive state. A failed operation is not a pass
unless the expected no-write/no-replay boundary held.

## Evidence-boundary recording rules

1. **Only physical runs count for physical claims.** Android emulator UI/
   lifecycle tests and QEMU image-manifest or boot checks document a different
   evidence layer; never cite them as proof of physical OTG writes, adapter
   compatibility, or hardware Secure Boot.
2. **Never upgrade an unrun or partially run case to PASS.** Mark each case
   `PASS`, `FAIL`, or `NOT RUN` with the exact subset executed. If a step was
   skipped (for example, no BIOS-capable PC), say which step was skipped.
3. **Keep Secure Boot and MOK separate.** Record Secure Boot disabled/enabled,
   whether MOK enrollment was prompted, and whether enrollment succeeded. A
   normal UEFI menu under Secure Boot disabled does not establish Secure Boot
   support.
4. **Separate read-only analysis from writes.** State whether the drive was
   empty, already Ventoy, or contained data; whether the operation was analyze,
   install, update, or repair; and whether existing data was preserved.
5. **Use non-sensitive identifiers only.** Record phone model, Android build,
   adapter/hub, drive model, capacity, hex VID:PID, and app build. Do not
   include personal filenames, ISO contents, or account details in shared
   diagnostics or logs.
6. **Capture the structured USB line with every log.** The diagnostics report
   and `ventoy_install_log.txt` should include the `USB transport:` line
   (`VID:PID`, `iface`/`alt`, `ifaces`, `pktIn`/`pktOut`, `probeBeforeReset`,
   block sizes/counts when known, `open=` outcome, and `cacheSync=` outcome).
7. **Record failures verbatim.** Include the short failure class/message and
   the last successful step. Do not paraphrase a failure as a success or omit
   the drive's resulting state after a disconnect or write-uncertain error.
8. **Keep existing evidence boundaries intact.** Until physical OTG cases are
   actually run and recorded, the published baseline remains 1.0.2
   (versionCode 21) with physical OTG writes and hardware Secure Boot/MOK
   enrollment unverified.
