#!/usr/bin/env bash
# Collect read-only physical OTG verification evidence from one adb device.
#
# Usage: scripts/collect-otg-verification.sh <adb-serial> [output-directory]
#
# This script only reads device properties, the installed package version, and
# the Ventoid log file. It does not push files, run app commands, modify device
# state, or write to any USB drive.

set -euo pipefail

usage() {
    cat >&2 <<'USAGE'
Usage: scripts/collect-otg-verification.sh <adb-serial> [output-directory]

Pulls the Ventoid install log and device build properties into a local
verification summary using read-only adb commands.

The USB drive and the device are not modified.
USAGE
}

if [[ $# -lt 1 || $# -gt 2 ]]; then
    usage
    exit 2
fi

serial="$1"
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
timestamp="$(date -u +%Y%m%dT%H%M%SZ)"
out_dir="${2:-$repo_root/build/otg-verification/${serial//[^A-Za-z0-9._-]/_}-$timestamp}"

if [[ ! "$serial" =~ ^[A-Za-z0-9._:-]+$ ]]; then
    echo "adb serial contains unsupported characters: $serial" >&2
    exit 2
fi

if ! command -v adb >/dev/null 2>&1; then
    echo "adb was not found in PATH" >&2
    exit 1
fi

adb_cmd=(adb -s "$serial")

state="$("${adb_cmd[@]}" get-state 2>/dev/null | tr -d '\r' || true)"
if [[ "$state" != "device" ]]; then
    echo "adb device '$serial' is not available (state: ${state:-none})" >&2
    exit 1
fi

mkdir -p "$out_dir"

props_file="$out_dir/device-props.txt"
package_file="$out_dir/package-info.txt"
log_file="$out_dir/ventoy_install_log.txt"
summary_file="$out_dir/verification-summary.md"

device_props=(
    ro.product.manufacturer
    ro.product.model
    ro.product.device
    ro.build.version.release
    ro.build.version.sdk
    ro.build.id
    ro.build.display.id
    ro.build.fingerprint
    ro.product.cpu.abi
)

: > "$props_file"
for prop in "${device_props[@]}"; do
    value="$("${adb_cmd[@]}" shell getprop "$prop" 2>/dev/null | tr -d '\r' || true)"
    printf '%s=%s\n' "$prop" "$value" >> "$props_file"
done

: > "$package_file"
"${adb_cmd[@]}" shell dumpsys package com.ventoid.app 2>/dev/null \
    | tr -d '\r' \
    | grep -E 'versionName=|versionCode=' \
    | head -n 4 > "$package_file" || true

remote_log="/sdcard/Android/data/com.ventoid.app/files/ventoy_install_log.txt"
log_status="pulled"
if ! "${adb_cmd[@]}" exec-out cat "$remote_log" > "$log_file" 2>/dev/null || [[ ! -s "$log_file" ]]; then
    # Fallback for debuggable builds; still a read-only cat through run-as.
    if ! "${adb_cmd[@]}" exec-out run-as com.ventoid.app cat "$remote_log" > "$log_file" 2>/dev/null \
        || [[ ! -s "$log_file" ]]; then
        rm -f "$log_file"
        log_status="unavailable (app log missing, empty, or inaccessible on this build)"
    fi
fi

commit="not recorded"
if git -C "$repo_root" rev-parse --short HEAD >/dev/null 2>&1; then
    commit="$(git -C "$repo_root" rev-parse --short HEAD)"
fi

{
    printf '# Ventoid physical OTG verification summary\n\n'
    printf -- '- Collected (UTC): %s\n' "$timestamp"
    printf -- '- adb serial: %s\n' "$serial"
    printf -- '- Repository commit: %s\n' "$commit"
    printf -- '- Log collection: %s\n' "$log_status"
    printf -- '- Collected files: `device-props.txt`, `package-info.txt`'
    if [[ -f "$log_file" ]]; then
        printf ', `ventoy_install_log.txt`'
    fi
    printf '\n\n'
    printf 'This summary was produced with read-only adb commands (`get-state`, `getprop`,\n'
    printf '`dumpsys package`, `exec-out cat`). Nothing was pushed to the device, no app\n'
    printf 'or shell write command was run, and no USB drive was written or mounted.\n\n'
    printf '## Device build properties\n\n'
    printf '```text\n'
    cat "$props_file"
    printf '```\n\n'
    printf '## Installed Ventoid package\n\n'
    if [[ -s "$package_file" ]]; then
        printf '```text\n'
        cat "$package_file"
        printf '```\n\n'
    else
        printf 'Package not installed or package info unavailable.\n\n'
    fi
    printf '## Physical setup (enter manually)\n\n'
    printf -- '- OTG adapter / hub:\n'
    printf -- '- Drive model and capacity:\n'
    printf -- '- Drive VID:PID (hex):\n'
    printf -- '- USB interface / alt setting:\n'
    printf -- '- probeBeforeReset:\n'
    printf -- '- Drive prior state (empty / Ventoy / data present):\n\n'
    printf '## USB transport and log evidence\n\n'
    if [[ -f "$log_file" ]]; then
        printf 'Pulled log: `%s` (%s bytes)\n\n' \
            "$(basename "$log_file")" "$(wc -c < "$log_file" | tr -d ' ')"
        printf 'Relevant transport and outcome lines (last 40 matches):\n\n'
        printf '```text\n'
        grep -E 'USB transport:|UsbDeviceOpener\.open|USB capacity:|cache-sync preflight:|MASS_STORAGE_RESET|EXCEPTION:' "$log_file" \
            | tail -n 40 || true
        printf '```\n\n'
    else
        printf 'Log file was not available. Open the app diagnostics report on the device\n'
        printf 'and save or share it manually, then attach it as evidence.\n\n'
    fi
    printf '## OTG validation matrix status (not run by this script)\n\n'
    printf '| Case | Result | Evidence |\n'
    printf '| --- | --- | --- |\n'
    printf '| M1: MASS_STORAGE_RESET-refusing drive regression | NOT RUN | |\n'
    printf '| M2: USB-A + OTG dongle MBR/UEFI/BIOS boot | NOT RUN | |\n'
    printf '| M3: Native USB-C/hub GPT + restart + update | NOT RUN | |\n'
    printf '| M4: Disconnect and cache-sync-unsupported negatives | NOT RUN | |\n\n'
    printf 'Fill each row only after a physical run and follow the evidence-boundary\n'
    printf 'rules in `docs/OTG_VALIDATION_MATRIX.md`. Emulator or QEMU results must be\n'
    printf 'recorded separately and never marked as physical OTG passes.\n'
} > "$summary_file"

echo "Wrote read-only OTG verification summary: $summary_file"
if [[ "$log_status" != "pulled" ]]; then
    echo "Warning: $log_status" >&2
fi
