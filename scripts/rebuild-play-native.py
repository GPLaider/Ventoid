#!/usr/bin/env python3
"""Replace the legacy JNI binaries in an unsigned Play bundle with 16 KiB builds."""

import argparse
from pathlib import Path
import re
import subprocess
from tempfile import NamedTemporaryFile, TemporaryDirectory
from zipfile import ZipFile


LIBAUMS = ("https://github.com/magnusja/libaums.git", "v0.10.0", "af89120aa434ccd97b985a6d66420c1b7e30a1ad")
LIBUSB = ("https://github.com/libusb/libusb.git", "v1.0.26", "4239bc3a50014b8e6a5a2a59df1fff3b7469543b")
COMPILERS = {
    "arm64-v8a": "aarch64-linux-android21-clang",
    "armeabi-v7a": "armv7a-linux-androideabi21-clang",
    "x86": "i686-linux-android21-clang",
    "x86_64": "x86_64-linux-android21-clang",
}
LIBUSB_FILES = (
    "core.c", "strerror.c", "descriptor.c", "hotplug.c", "io.c", "sync.c",
    "os/linux_usbfs.c", "os/events_posix.c", "os/threads_posix.c", "os/linux_netlink.c",
)


def capture(*command):
    return subprocess.check_output(command, text=True)


def clone(source, path):
    url, tag, revision = source
    subprocess.run(["git", "clone", "--quiet", "--depth", "1", "--branch", tag, url, path], check=True)
    if capture("git", "-C", path, "rev-parse", "HEAD").strip() != revision:
        raise ValueError(f"Unexpected source revision for {url}")


def build_libraries(toolchain, libaums, libusb, output, abi):
    output.mkdir()
    compiler = toolchain / COMPILERS[abi]

    def build(name, sources, *flags):
        destination = output / name
        subprocess.run([
            compiler, "-O2", "-fPIC", "-shared", "-Wl,-z,max-page-size=16384",
            "-Wl,--no-undefined", f"-Wl,-soname,{name}", *sources, *flags, "-o", destination,
        ], check=True)
        lines = capture(toolchain / "llvm-readelf", "-lW", destination).splitlines()
        load_alignment = [int(line.split()[-1], 16) for line in lines if line.strip().startswith("LOAD ")]
        if not load_alignment or min(load_alignment) < 16384:
            raise ValueError(f"Invalid PT_LOAD alignment for {abi}/{name}: {load_alignment}")
        return destination

    core = libaums / "libaums/src/c"
    communication = libaums / "libusbcommunication/src/c"
    usb_source = libusb / "libusb"
    return [
        build("liberrno-lib.so", [core / "errno.c"]),
        build("libusb-lib.so", [core / "usb.c"], "-llog"),
        build("liblibusb.so", [usb_source / file for file in LIBUSB_FILES],
              f"-I{libusb / 'android'}", f"-I{usb_source}", "-llog"),
        build("liblibusbcom.so", [communication / "usb.c"], f"-I{usb_source}", f"-L{output}", "-llibusb", "-llog"),
    ]


def jni_symbols(toolchain, library):
    symbols = capture(toolchain / "llvm-nm", "--dynamic", "--defined-only", library)
    return set(re.findall(r"\bJava_\w+", symbols))


def rebuild_bundle(args):
    if args.input.resolve() == args.output.resolve():
        raise ValueError("The input and output bundle must be different files")
    with TemporaryDirectory(prefix="ventoid-play-") as directory, ZipFile(args.input) as original:
        root = Path(directory)
        signed = re.compile(r"META-INF/[^/]+\.(SF|RSA|DSA|EC)$", re.I)
        if any(signed.fullmatch(name) for name in original.namelist()):
            raise ValueError("Use an unsigned bundle and sign only after replacing its native libraries")
        libaums = root / "libaums"
        libusb = root / "libusb"
        clone(LIBAUMS, libaums)
        clone(LIBUSB, libusb)
        # JNI array release takes an integer mode. Zero retains the old copy-back behavior.
        usb_jni = libaums / "libusbcommunication/src/c/usb.c"
        corrected, changes = re.subn(r"(Release(?:Long|Byte)ArrayElements\([^\n]+), NULL\);", r"\1, 0);", usb_jni.read_text())
        if changes != 3:
            raise ValueError("Unexpected libaums JNI source")
        usb_jni.write_text(corrected)
        replacements = {}
        for abi in COMPILERS:
            for library in build_libraries(args.toolchain, libaums, libusb, root / abi, abi):
                name = f"base/lib/{abi}/{library.name}"
                reference = root / "original.so"
                reference.write_bytes(original.read(name))
                if jni_symbols(args.toolchain, reference) != jni_symbols(args.toolchain, library):
                    raise ValueError(f"JNI exports changed for {name}")
                replacements[name] = library
        bundled_libraries = {name for name in original.namelist() if name.startswith("base/lib/") and name.endswith(".so")}
        if bundled_libraries != replacements.keys():
            raise ValueError(f"Unexpected native library set: {bundled_libraries ^ replacements.keys()}")

        args.output.parent.mkdir(parents=True, exist_ok=True)
        with NamedTemporaryFile(dir=args.output.parent, prefix="ventoid-play-", delete=False) as temporary:
            staged = Path(temporary.name)
        try:
            with ZipFile(staged, "w") as updated:
                for entry in original.infolist():
                    replacement = replacements.get(entry.filename)
                    content = original.read(entry) if replacement is None else replacement.read_bytes()
                    updated.writestr(entry, content)
            staged.replace(args.output)
        finally:
            staged.unlink(missing_ok=True)
        print(f"Validated and rebuilt {len(replacements)} libraries for four ABIs: {args.output}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--toolchain", type=Path, required=True, help="Android NDK LLVM bin directory")
    rebuild_bundle(parser.parse_args())
