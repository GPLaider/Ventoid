#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VENTOY_SRC="${VENTOY_SRC:-$ROOT_DIR/build/ventoy-src}"
OUT_IMG="${OUT_IMG:-$ROOT_DIR/app/src/main/assets/ventoy/ventoy.disk.img}"
OUT_SHA256="${OUT_SHA256:-${OUT_IMG}.sha256}"
# Remove only the temporary directory this invocation owns.
WORK_DIR="$(mktemp -d "${WORK_DIR:-${TMPDIR:-/tmp}}/ventoy-disk-img.XXXXXX")"
# Keep FAT metadata independent of fdroidserver's checkout-dependent epoch.
SOURCE_DATE_EPOCH="${VENTOID_IMAGE_EPOCH:-1735689600}"
export SOURCE_DATE_EPOCH
export TZ=UTC
DEBLOB_FDROID="${DEBLOB_FDROID:-1}"

cleanup() {
    rm -rf "$WORK_DIR"
}

trap cleanup EXIT

need() {
    command -v "$1" >/dev/null 2>&1 || {
        echo "missing required tool: $1" >&2
        exit 1
    }
}

need awk
need date
need dd
need faketime
need find
need grep
need mkfs.vfat
need mcopy
need mmd
need gzip
need python3
need sha256sum
need sort
need tar
need touch

INSTALL_DIR="$VENTOY_SRC/INSTALL"
GRUB_DIR="$INSTALL_DIR/grub"

if [ ! -d "$INSTALL_DIR" ] || [ ! -d "$GRUB_DIR" ]; then
    cat >&2 <<EOF
VENTOY_SRC must point at a built Ventoy source/release tree containing INSTALL/.
Expected paths:
  \$VENTOY_SRC/INSTALL/grub
  \$VENTOY_SRC/INSTALL/EFI
  \$VENTOY_SRC/INSTALL/ventoy
EOF
    exit 1
fi

if ! grep -q 'set.*VENTOY_VERSION=' "$GRUB_DIR/grub.cfg"; then
    echo "cannot determine Ventoy version from $GRUB_DIR/grub.cfg" >&2
    exit 1
fi

for required_rel in \
    "grub/i386-pc/command.lst" \
    "grub/i386-efi/command.lst" \
    "grub/x86_64-efi/command.lst" \
    "grub/arm64-efi/command.lst" \
    "grub/mips64el-efi/command.lst" \
    "ventoy/ventoy.cpio" \
    "ventoy/ventoy_x86.cpio" \
    "ventoy/ventoy_arm64.cpio" \
    "ventoy/ventoy_mips64.cpio" \
    "ventoy/vtloopex.cpio" \
    "EFI/BOOT/BOOTX64.EFI" \
    "EFI/BOOT/mmx64.efi" \
    "EFI/BOOT/fbx64.efi" \
    "EFI/BOOT/grubx64_real.efi"; do
    if [ ! -f "$INSTALL_DIR/$required_rel" ]; then
        cat >&2 <<EOF
Missing required VTOYEFI payload in VENTOY_SRC: $INSTALL_DIR/$required_rel
Ventoy v1.1.19+ removed compiled GRUB modules and cpio archives from the git tree.
Run scripts/build-ventoy-source-artifacts.sh first and inject the verified x86_64
Secure Boot EFI files before building ventoy.disk.img.
EOF
        exit 1
    fi
done

mkdir -p "$WORK_DIR/root/grub" "$(dirname "$OUT_IMG")"

cp -a "$GRUB_DIR/grub.cfg" "$WORK_DIR/root/grub/"
python3 "$ROOT_DIR/scripts/fdroid/sanitize_grub.py" "$WORK_DIR/root/grub/grub.cfg"
find "$GRUB_DIR" -mindepth 1 -maxdepth 1 ! -name grub.cfg -exec cp -a '{}' "$WORK_DIR/root/grub/" ';'

(
    cd "$WORK_DIR/root/grub"
    tar --sort=name --mtime="@$SOURCE_DATE_EPOCH" --owner=0 --group=0 --numeric-owner -cf - ./help | gzip -n > help.tar.gz
    rm -rf ./help

    vtlangtitle="$(grep VTLANG_LANGUAGE_NAME menu/zh_CN.json | awk -F\" '{print $4}')"
    {
        echo "menuentry \"zh_CN  -  $vtlangtitle\" --class=menu_lang_item --class=debug_menu_lang --class=F5tool {"
        echo "    vt_load_menu_lang zh_CN"
        echo "}"
        find menu -mindepth 1 -maxdepth 1 -type f ! -name zh_CN.json -printf '%f\n' | sort | while read -r vtlang; do
            vtlangname="${vtlang%.*}"
            vtlangtitle="$(grep VTLANG_LANGUAGE_NAME "menu/$vtlang" | awk -F\" '{print $4}')"
            echo "menuentry \"$vtlangname  -  $vtlangtitle\" --class=menu_lang_item --class=debug_menu_lang --class=F5tool {"
            echo "    vt_load_menu_lang $vtlangname"
            echo "}"
        done
        echo "menuentry \"\$VTLANG_RETURN_PREVIOUS\" --class=vtoyret VTOY_RET {"
        echo "        echo \"Return ...\""
        echo "}"
    } > menulang.cfg

    tar --sort=name --mtime="@$SOURCE_DATE_EPOCH" --owner=0 --group=0 --numeric-owner -cf - ./menu | gzip -n > menu.tar.gz
    rm -rf ./menu
)

cp -a "$INSTALL_DIR/ventoy" "$WORK_DIR/root/"
cp -a "$INSTALL_DIR/EFI" "$WORK_DIR/root/"
mkdir -p "$WORK_DIR/root/tool"

# Always exclude Microsoft bootmgr/BCD payloads without a verified
# redistribution basis, even when DEBLOB_FDROID is disabled.
rm -f "$WORK_DIR/root/ventoy/common_bootmgr.xz" "$WORK_DIR/root/ventoy/common_bcd.xz"
if [ -e "$WORK_DIR/root/ventoy/common_bootmgr.xz" ] || [ -L "$WORK_DIR/root/ventoy/common_bootmgr.xz" ] ||
    [ -e "$WORK_DIR/root/ventoy/common_bcd.xz" ] || [ -L "$WORK_DIR/root/ventoy/common_bcd.xz" ]; then
    echo "failed to remove common_bootmgr.xz/common_bcd.xz from staged tree" >&2
    exit 1
fi

# Always ship the MOK enrollment certificate used by the Secure Boot chain.
if [ -f "$INSTALL_DIR/tool/ENROLL_THIS_KEY_IN_MOKMANAGER.cer" ]; then
    cp -a "$INSTALL_DIR/tool/ENROLL_THIS_KEY_IN_MOKMANAGER.cer" "$WORK_DIR/root/"
fi

if [ "$DEBLOB_FDROID" != "1" ]; then
    dd status=none bs=1024 count=16 if="$INSTALL_DIR/tool/i386/vtoycli" of="$WORK_DIR/root/tool/mount.exfat-fuse_i386"
    dd status=none bs=1024 count=16 if="$INSTALL_DIR/tool/x86_64/vtoycli" of="$WORK_DIR/root/tool/mount.exfat-fuse_x86_64"
    dd status=none bs=1024 count=16 if="$INSTALL_DIR/tool/aarch64/vtoycli" of="$WORK_DIR/root/tool/mount.exfat-fuse_aarch64"
else
    # Ventoy's legacy BIOS self-check (ventoy_cmd.c) only checks that
    # tool/mount.exfat-fuse_aarch64 can be opened, failing with error 4098 if absent.
    # Ship non-executable text markers instead of truncated ELF slices for F-Droid.
    for arch in i386 x86_64 aarch64; do
        printf 'Ventoy compatibility marker (non-executable)\n' >"$WORK_DIR/root/tool/mount.exfat-fuse_${arch}"
    done
fi

if [ "$DEBLOB_FDROID" = "1" ]; then
    # Strip non-Secure-Boot prebuilt blobs only. Keep the x86_64 Secure Boot chain:
    # Rocky-signed BOOTX64.EFI + mmx64.efi, Ventoy fbx64.efi fallback, and grubx64_real.efi.
    # These firmware-trusted files are pinned and verified as documented in ASSET_PROVENANCE.md.
    rm -rf "$WORK_DIR/root/ventoy/7z" "$WORK_DIR/root/ventoy/imdisk"
    rm -f "$WORK_DIR/root/ventoy/memdisk"
    if [ -e "$WORK_DIR/root/ventoy/7z" ] || [ -e "$WORK_DIR/root/ventoy/imdisk" ] ||
        [ -e "$WORK_DIR/root/ventoy/memdisk" ]; then
        echo "failed to remove legacy non-Secure-Boot blobs from staged tree" >&2
        exit 1
    fi
fi

find "$WORK_DIR/root/grub/i386-pc" -name '*.img' -delete 2>/dev/null || true

find "$WORK_DIR/root" -exec touch -h -d "@$SOURCE_DATE_EPOCH" '{}' +

rm -f "$OUT_IMG"
dd if=/dev/zero of="$OUT_IMG" bs=1M count=32 status=none
mkfs.vfat --invariant -F 16 -n VTOYEFI -s 1 -i 56544f59 "$OUT_IMG" >/dev/null
FAT_BUILD_TIME="$(date -u -d "@$SOURCE_DATE_EPOCH" '+%Y-%m-%d %H:%M:%S')"

copy_tree() {
    local src="$1"
    local dst="$2"
    faketime -f "$FAT_BUILD_TIME" mmd -i "$OUT_IMG" "$dst" 2>/dev/null || true
    find "$src" -mindepth 1 -maxdepth 1 | sort | while read -r child; do
        local base
        base="$(basename "$child")"
        if [ -d "$child" ]; then
            copy_tree "$child" "$dst/$base"
        else
            mcopy -m -i "$OUT_IMG" "$child" "$dst/$base"
        fi
    done
}

copy_tree "$WORK_DIR/root" ::

python3 "$ROOT_DIR/scripts/fdroid/fat16_free.py" blank "$OUT_IMG"
python3 "$ROOT_DIR/scripts/fdroid/fat16_free.py" check "$OUT_IMG"

(
    cd "$(dirname "$OUT_IMG")"
    sha256sum "$(basename "$OUT_IMG")"
) | tee "$OUT_SHA256"
