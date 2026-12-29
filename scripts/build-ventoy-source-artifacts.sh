#!/usr/bin/env bash
# Build Ventoy v1.1.19+ compile-time VTOYEFI artifacts (vtchmod, cpio archives,
# and all five GRUB 2.04 target module trees) from upstream sources on Linux.
#
# Usage:
#   VENTOY_SRC=/path/to/Ventoy GRUB_TARBALL=/path/to/grub-2.04.tar.xz \
#     bash scripts/build-ventoy-source-artifacts.sh
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VENTOY_SRC="$(cd "${VENTOY_SRC:-$ROOT_DIR/build/ventoy-src}" && pwd)"
GRUB_TARBALL="${GRUB_TARBALL:-$VENTOY_SRC/GRUB2/grub-2.04.tar.xz}"
EXPECTED_GRUB_SHA256="e5292496995ad42dabe843a0192cf2a2c502e7ffcc7479398232b10a472df77d"
WORK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/ventoy-src-build.XXXXXX")"
JOBS="${JOBS:-$(nproc 2>/dev/null || echo 2)}"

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

for tool in \
    autoconf automake autopoint bison cpio flex g++ gawk gcc \
    i686-linux-gnu-gcc i686-linux-gnu-objcopy i686-linux-gnu-strip \
    i686-linux-gnu-nm i686-linux-gnu-ranlib \
    aarch64-linux-gnu-gcc aarch64-linux-gnu-objcopy aarch64-linux-gnu-strip \
    aarch64-linux-gnu-nm aarch64-linux-gnu-ranlib \
    mips64el-linux-gnuabi64-gcc mips64el-linux-gnuabi64-objcopy mips64el-linux-gnuabi64-strip \
    mips64el-linux-gnuabi64-nm mips64el-linux-gnuabi64-ranlib \
    make musl-gcc pkg-config python3 sha256sum strip tar xz; do
    need "$tool"
done

if [ ! -f "$VENTOY_SRC/BUSYBOX/chmod/vtchmod.c" ] || [ ! -d "$VENTOY_SRC/GRUB2/MOD_SRC/grub-2.04" ]; then
    echo "VENTOY_SRC does not look like a Ventoy source checkout: $VENTOY_SRC" >&2
    exit 1
fi

if [ ! -f "$GRUB_TARBALL" ]; then
    echo "Missing GNU GRUB 2.04 source tarball: $GRUB_TARBALL" >&2
    exit 1
fi

ACTUAL_GRUB_SHA256="$(sha256sum "$GRUB_TARBALL" | awk '{print $1}')"
if [ "$ACTUAL_GRUB_SHA256" != "$EXPECTED_GRUB_SHA256" ]; then
    echo "GRUB 2.04 tarball SHA-256 mismatch: expected $EXPECTED_GRUB_SHA256 got $ACTUAL_GRUB_SHA256" >&2
    exit 1
fi

# GRUB 2.04 autogen.sh invokes `python`; provide a local shim when only python3 exists.
BIN_SHIM="$WORK_DIR/bin"
mkdir -p "$BIN_SHIM"
if ! command -v python >/dev/null 2>&1; then
    ln -sf "$(command -v python3)" "$BIN_SHIM/python"
    export PATH="$BIN_SHIM:$PATH"
fi
PYTHON="$(command -v python3)"
export PYTHON

# 1. Build vtchmod binaries from source and populate IMG/cpio_* trees.
(
    cd "$VENTOY_SRC/BUSYBOX/chmod"
    i686-linux-gnu-gcc -Os -static vtchmod.c -o "$WORK_DIR/vtchmod32"
    gcc -Os -static vtchmod.c -o "$WORK_DIR/vtchmod64"
    musl-gcc -Os -static vtchmod.c -o "$WORK_DIR/vtchmod64_musl"
    aarch64-linux-gnu-gcc -Os -static vtchmod.c -o "$WORK_DIR/vtchmodaa64"
    mips64el-linux-gnuabi64-gcc -mips64r2 -mabi=64 -Os -static vtchmod.c -o "$WORK_DIR/vtchmodm64e"

    i686-linux-gnu-strip --strip-all "$WORK_DIR/vtchmod32"
    strip --strip-all "$WORK_DIR/vtchmod64" "$WORK_DIR/vtchmod64_musl"
    aarch64-linux-gnu-strip --strip-all "$WORK_DIR/vtchmodaa64"
    mips64el-linux-gnuabi64-strip --strip-all "$WORK_DIR/vtchmodm64e"
    chmod 755 "$WORK_DIR"/vtchmod*

    cp -f "$WORK_DIR/vtchmod32" "$WORK_DIR/vtchmod64" "$WORK_DIR/vtchmod64_musl" \
        "$VENTOY_SRC/IMG/cpio_x86/ventoy/busybox/"
    cp -f "$WORK_DIR/vtchmodaa64" "$VENTOY_SRC/IMG/cpio_arm64/ventoy/busybox/"
    cp -f "$WORK_DIR/vtchmodm64e" "$VENTOY_SRC/IMG/cpio_mips64/ventoy/busybox/"
)

# 2. Build Ventoy initrd/runtime cpio archives.
(
    cd "$VENTOY_SRC/IMG"
    sh mkcpio.sh
    sh mkloopex.sh
)

# 3. Build all five Ventoy-patched GRUB 2.04 targets in an isolated staging tree.
GRUB_STAGE="$WORK_DIR/Ventoy"
mkdir -p \
    "$GRUB_STAGE/GRUB2/SRC" \
    "$GRUB_STAGE/GRUB2/NBP" \
    "$GRUB_STAGE/GRUB2/PXE" \
    "$GRUB_STAGE/INSTALL/grub/i386-pc" \
    "$GRUB_STAGE/INSTALL/grub" \
    "$GRUB_STAGE/INSTALL/EFI/BOOT"

cp -a "$VENTOY_SRC/GRUB2/MOD_SRC" "$GRUB_STAGE/GRUB2/"
tar -xf "$GRUB_TARBALL" -C "$GRUB_STAGE/GRUB2/SRC/"
cp -a "$GRUB_STAGE/GRUB2/MOD_SRC/grub-2.04" "$GRUB_STAGE/GRUB2/SRC/"

GRUB_SRC="$GRUB_STAGE/GRUB2/SRC/grub-2.04"
GRUB_PREFIX="$GRUB_STAGE/GRUB2/INSTALL"

(
    cd "$GRUB_SRC"
    python3 - "$GRUB_SRC/configure.ac" <<'PATCH_AC'
from pathlib import Path
import sys

path = Path(sys.argv[1])
old = b'if ( test x"$platform" != xemu && x"$platform" != mips64el-efi ) ; then'
new = b'if test x"$platform" != xemu && test x"$target_cpu-$platform" != xmips64el-efi ; then'
data = path.read_bytes()
if data.count(old) != 1:
    raise SystemExit("expected one GRUB configure platform guard")
path.write_bytes(data.replace(old, new, 1))
PATCH_AC
    ./autogen.sh
)

build_grub_target() {
    local install_arg="$1"
    shift
    (
        cd "$GRUB_SRC"
        if [ -f Makefile ]; then
            make distclean >/dev/null
        fi
        ./configure --disable-werror --prefix="$GRUB_PREFIX/" "$@"
        make -j"$JOBS"
        sh -e install.sh "$install_arg"
    )
}

build_grub_target "uefi" \
    --with-platform=efi

build_grub_target "i386efi" \
    --target=i386 --with-platform=efi \
    TARGET_CC=i686-linux-gnu-gcc \
    TARGET_OBJCOPY=i686-linux-gnu-objcopy \
    TARGET_STRIP=i686-linux-gnu-strip \
    TARGET_NM=i686-linux-gnu-nm \
    TARGET_RANLIB=i686-linux-gnu-ranlib

build_grub_target "" \
    --target=i386 --with-platform=pc \
    TARGET_CC=i686-linux-gnu-gcc \
    TARGET_OBJCOPY=i686-linux-gnu-objcopy \
    TARGET_STRIP=i686-linux-gnu-strip \
    TARGET_NM=i686-linux-gnu-nm \
    TARGET_RANLIB=i686-linux-gnu-ranlib

build_grub_target "arm64" \
    --target=aarch64 --with-platform=efi \
    TARGET_CC=aarch64-linux-gnu-gcc \
    TARGET_OBJCOPY=aarch64-linux-gnu-objcopy \
    TARGET_STRIP=aarch64-linux-gnu-strip \
    TARGET_NM=aarch64-linux-gnu-nm \
    TARGET_RANLIB=aarch64-linux-gnu-ranlib

build_grub_target "mips64el" \
    --target=mips64el --with-platform=efi \
    TARGET_CC="mips64el-linux-gnuabi64-gcc -mabi=64" \
    TARGET_CCASFLAGS="-fno-PIC -fno-PIE" \
    TARGET_OBJCOPY=mips64el-linux-gnuabi64-objcopy \
    TARGET_STRIP=mips64el-linux-gnuabi64-strip \
    TARGET_NM=mips64el-linux-gnuabi64-nm \
    TARGET_RANLIB=mips64el-linux-gnuabi64-ranlib

for arch in x86_64-efi i386-efi i386-pc arm64-efi mips64el-efi; do
    rm -rf "$VENTOY_SRC/INSTALL/grub/$arch"
    cp -a "$GRUB_STAGE/INSTALL/grub/$arch" "$VENTOY_SRC/INSTALL/grub/$arch"
done

for efi in BOOTAA64.EFI BOOTMIPS.EFI grubia32_real.efi grubx64_real.efi; do
    cp -f "$GRUB_STAGE/INSTALL/EFI/BOOT/$efi" "$VENTOY_SRC/INSTALL/EFI/BOOT/$efi"
done

for req in \
    INSTALL/grub/x86_64-efi/command.lst \
    INSTALL/grub/i386-efi/command.lst \
    INSTALL/grub/i386-pc/command.lst \
    INSTALL/grub/arm64-efi/command.lst \
    INSTALL/grub/mips64el-efi/command.lst \
    INSTALL/ventoy/ventoy.cpio \
    INSTALL/ventoy/ventoy_x86.cpio \
    INSTALL/ventoy/ventoy_arm64.cpio \
    INSTALL/ventoy/ventoy_mips64.cpio \
    INSTALL/ventoy/vtloopex.cpio; do
    if [ ! -f "$VENTOY_SRC/$req" ]; then
        echo "Expected built artifact is missing: $VENTOY_SRC/$req" >&2
        exit 1
    fi
done

echo "Built Ventoy source artifacts in $VENTOY_SRC/INSTALL"
