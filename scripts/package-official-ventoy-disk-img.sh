#!/usr/bin/env bash
# Package official Ventoy VTOYEFI with non-SB blobs stripped and SB chain retained.
# Usage:
#   OFFICIAL_IMG=/path/to/ventoy.disk.img bash scripts/package-official-ventoy-disk-img.sh
#   or
#   VENTOY_RELEASE_DIR=/path/to/ventoy-X.Y.Z bash scripts/package-official-ventoy-disk-img.sh
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_IMG="${OUT_IMG:-$ROOT_DIR/app/src/main/assets/ventoy/ventoy.disk.img}"
OUT_SHA256="${OUT_SHA256:-${OUT_IMG}.sha256}"
SOURCE_DATE_EPOCH="${VENTOID_IMAGE_EPOCH:-1735689600}"
export SOURCE_DATE_EPOCH
export TZ=UTC
TMP_SRC=""
STAGE_DIR=""
STAGE_IMG=""
STAGE_SHA=""

cleanup() {
    if [ -n "$STAGE_DIR" ]; then
        rm -rf "$STAGE_DIR"
    fi
    if [ -n "$TMP_SRC" ]; then
        rm -f "$TMP_SRC"
    fi
}

trap cleanup EXIT

need() {
    command -v "$1" >/dev/null 2>&1 || {
        echo "missing required tool: $1" >&2
        exit 1
    }
}

need cp
need mcopy
need mdel
need mdeltree
need mdir
need mktemp
need mv
need python3
need sha256sum

SRC_IMG="${OFFICIAL_IMG:-}"
if [ -z "$SRC_IMG" ] && [ -n "${VENTOY_RELEASE_DIR:-}" ]; then
    if [ -f "$VENTOY_RELEASE_DIR/ventoy/ventoy.disk.img" ]; then
        SRC_IMG="$VENTOY_RELEASE_DIR/ventoy/ventoy.disk.img"
    elif [ -f "$VENTOY_RELEASE_DIR/ventoy/ventoy.disk.img.xz" ]; then
        need xz
        TMP_SRC="$(mktemp "${TMPDIR:-/tmp}/ventoy-disk.XXXXXX.img")"
        xz -dc "$VENTOY_RELEASE_DIR/ventoy/ventoy.disk.img.xz" >"$TMP_SRC"
        SRC_IMG="$TMP_SRC"
    fi
fi

if [ -z "$SRC_IMG" ] || [ ! -f "$SRC_IMG" ]; then
    cat >&2 <<EOF
Provide OFFICIAL_IMG=/path/to/ventoy.disk.img or VENTOY_RELEASE_DIR=/path/to/ventoy-X.Y.Z
(the extracted ventoy-*-linux release tree containing ventoy/ventoy.disk.img[.xz]).
EOF
    exit 1
fi

python3 - "$SRC_IMG" "$OUT_IMG" "$OUT_SHA256" <<'PY'
import os
import sys

src, img, sha = sys.argv[1:4]

def alias(a, b):
    if os.path.realpath(a) == os.path.realpath(b):
        return True
    try:
        return os.path.exists(a) and os.path.exists(b) and os.path.samefile(a, b)
    except OSError:
        return False

for label, path in (("OUT_IMG", img), ("OUT_SHA256", sha)):
    if os.path.isdir(path) or os.path.isdir(os.path.realpath(path)) or path.endswith(os.sep):
        raise SystemExit(f"{label} must not be a directory: {path}")

for label, path in (("OUT_IMG", img), ("OUT_SHA256", sha)):
    if alias(path, src):
        raise SystemExit(f"{label} must not alias source image: {path}")

if alias(img, sha):
    raise SystemExit("OUT_IMG and OUT_SHA256 must not alias each other")
PY

# Delete an image path, tolerating an explicit "not found" but never a failure.
delete_image_path() {
    local img="$1"
    local path="$2"
    local kind="$3"
    local output status=0

    output="$(LC_ALL=C mdir -i "$img" "::/$path" 2>&1)" || status=$?
    if [ "$status" -ne 0 ]; then
        case "$output" in
            *"not found"*)
                return 0
                ;;
            *)
                printf '%s\n' "$output" >&2
                echo "cannot inspect ::/$path in $img" >&2
                return 1
                ;;
        esac
    fi

    case "$kind" in
        dir)
            if ! mdeltree -i "$img" "::/$path"; then
                echo "failed to delete directory ::/$path from $img" >&2
                return 1
            fi
            ;;
        file)
            if ! mdel -i "$img" "::/$path"; then
                echo "failed to delete file ::/$path from $img" >&2
                return 1
            fi
            ;;
        *)
            echo "internal error: unknown path kind: $kind" >&2
            return 1
            ;;
    esac

    status=0
    output="$(LC_ALL=C mdir -i "$img" "::/$path" 2>&1)" || status=$?
    if [ "$status" -eq 0 ]; then
        echo "failed to remove ::/$path from $img" >&2
        return 1
    fi
    case "$output" in
        *"not found"*)
            return 0
            ;;
        *)
            printf '%s\n' "$output" >&2
            echo "cannot verify removal of ::/$path from $img" >&2
            return 1
            ;;
    esac
}

mkdir -p "$(dirname "$OUT_IMG")" "$(dirname "$OUT_SHA256")"
STAGE_DIR="$(mktemp -d "$(dirname "$OUT_IMG")/.ventoy-disk-stage.XXXXXX")"
# Caller-selected output names must never collide with each other or the GRUB scratch file here.
STAGE_IMG="$STAGE_DIR/ventoy.disk.img"
STAGE_SHA="$STAGE_DIR/ventoy.disk.img.sha256"
cp -f "$SRC_IMG" "$STAGE_IMG"

# Strip non-Secure-Boot prebuilt blobs and files without a verified
# redistribution basis. Any actual deletion failure aborts before publish.
delete_image_path "$STAGE_IMG" "ventoy/imdisk" dir
delete_image_path "$STAGE_IMG" "ventoy/7z" dir
delete_image_path "$STAGE_IMG" "ventoy/memdisk" file
delete_image_path "$STAGE_IMG" "ventoy/common_bootmgr.xz" file
delete_image_path "$STAGE_IMG" "ventoy/common_bcd.xz" file

# Remove only the nonstandard WinPE WIMBOOT fallback arm from grub.cfg.
GRUB_CONFIG_TMP="$STAGE_DIR/config-to-filter"
if ! mcopy -o -i "$STAGE_IMG" "::/grub/grub.cfg" "$GRUB_CONFIG_TMP"; then
    echo "failed to extract ::/grub/grub.cfg from staged image" >&2
    exit 1
fi
python3 "$ROOT_DIR/scripts/fdroid/sanitize_grub.py" "$GRUB_CONFIG_TMP"
python3 - "$GRUB_CONFIG_TMP" "$SOURCE_DATE_EPOCH" <<'PY'
import os
import sys

epoch = int(sys.argv[2])
os.utime(sys.argv[1], (epoch, epoch))
PY
if ! mcopy -o -m -i "$STAGE_IMG" "$GRUB_CONFIG_TMP" "::/grub/grub.cfg"; then
    echo "failed to update ::/grub/grub.cfg in staged image" >&2
    exit 1
fi

# Zero all unallocated FAT16 data clusters after mtools deletions.
python3 "$ROOT_DIR/scripts/fdroid/fat16_free.py" blank "$STAGE_IMG"
python3 "$ROOT_DIR/scripts/fdroid/fat16_free.py" check "$STAGE_IMG"

STAGE_HASH_LINE="$(sha256sum "$STAGE_IMG")"
STAGE_HASH="${STAGE_HASH_LINE%% *}"
if ! [[ "$STAGE_HASH" =~ ^[0-9a-f]{64}$ ]]; then
    echo "failed to compute SHA-256 for staged image" >&2
    exit 1
fi
printf '%s  %s\n' "$STAGE_HASH" "$(basename "$OUT_IMG")" >"$STAGE_SHA"

# Publish only after every check has succeeded.
mv -f "$STAGE_IMG" "$OUT_IMG"
STAGE_IMG=""
mv -f "$STAGE_SHA" "$OUT_SHA256"
STAGE_SHA=""

echo "Wrote $OUT_IMG"
