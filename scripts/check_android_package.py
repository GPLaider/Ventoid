#!/usr/bin/env python3
"""Check Ventoid APK or AAB payloads and keep the optional importer isolated."""
import argparse
from pathlib import Path
from zipfile import ZipFile

ASSETS = Path(__file__).resolve().parents[1] / "app/src/main/assets"
IMAGES = ("boot/boot.img", "boot/core.img", "ventoy/ventoy.disk.img", "ventoy/ventoy.disk.img.sha256")
IMPORTER = (
    b"Lorg/tukaani/xz/XZInputStream;",
    b"Lcom/ventoid/app/install/VentoyArchive;",
    b"Lcom/ventoid/app/install/LocalVentoyPackage;",
    b"Lcom/ventoid/app/install/VentoyImageFilter;",
    b"Lcom/ventoid/app/LocalPackagePanel;",
)


def check(path: Path, local: bool) -> None:
    with ZipFile(path) as package:
        prefix = "base/" if path.suffix == ".aab" else ""
        for image in IMAGES:
            entry = prefix + "assets/" + image
            if local:
                if entry in package.namelist():
                    raise ValueError(f"{entry} found in local-package build")
            elif package.read(entry) != (ASSETS / image).read_bytes():
                raise ValueError(f"{image} differs from the verified source assets")

        notice = prefix + "assets/licenses/XZ-0BSD.txt"
        if (notice in package.namelist()) != local:
            raise ValueError("Unexpected XZ license packaging")
        dex = [package.read(name) for name in package.namelist() if name.endswith(".dex")]
        if not dex:
            raise ValueError("No Android code in package")
        for name in IMPORTER:
            if any(name in data for data in dex) != local:
                raise ValueError(f"Unexpected importer class packaging for {name.decode()}")
    print(f"{path.name} passed ({'local package' if local else 'bundled images'})")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--local-package", action="store_true")
    parser.add_argument("packages", nargs="+", type=Path)
    args = parser.parse_args()
    for file in args.packages:
        check(file, args.local_package)
