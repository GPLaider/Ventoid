# Bundled Asset Provenance

These bundled boot assets are treated as release-critical inputs and are verified at runtime before installation starts.

## Source baseline

- Upstream project: `ventoy/Ventoy`
- Upstream version: `1.1.19`
- Upstream tag commit: `ddea24e438671d4ce84e2223ae050ad9f5e0766c`
- Packaging note:
  - `boot.img` and `core.img` are documented in `app/src/main/assets/boot/README.txt`
  - `ventoy.disk.img` is the Ventoy 1.1.19 official VTOYEFI partition image (from `ventoy-1.1.19-linux.tar.gz` → `ventoy/ventoy.disk.img.xz`), with non-Secure-Boot prebuilt blobs removed (`imdisk`, `memdisk`, `7z`, `common_bootmgr.xz`, `common_bcd.xz`) and the nonstandard WinPE WIMBOOT fallback removed from `grub.cfg`. The x86_64 Secure Boot chain is retained and signed EFI files are unchanged.

## Local-package debug build

The [optional importer](docs/DEVELOPMENT_BUILDS.md) checks both the
unpacked components and the final image digest. Its archive sizes, hashes,
paths and cleanup map are specific to 1.1.19. When updating the bundled
assets, review `VentoyArchive.kt` and `VentoyImageFilter.kt` under
`app/src/archive` separately. Validate both official archives against
the newly packaged output before changing the supported version. The
bundled app and F-Droid source build exclude this importer and XZ for Java.

## Packaging `ventoy.disk.img`

The shipped 32 MiB Ventoy EFI partition image is packaged from the verified
official release image without root privileges:

```sh
export VENTOY_RELEASE_DIR=/path/to/ventoy-1.1.19
bash scripts/package-official-ventoy-disk-img.sh
```

Required host tools:

- `python3` for the new helper `scripts/fdroid/sanitize_grub.py` and `scripts/fdroid/fat16_free.py`
- `mtools` for `mcopy`, `mdir`, `mdel`, and `mdeltree`
- `xz` when the release image is compressed
- standard Unix tools: `cp`, `sha256sum`

Upstream refreshes are intentionally manual. Before running the updater, review
the selected Ventoy release notes and archive layout, then pass the exact version:

```powershell
pwsh -NoProfile -File scripts/Update-VentoyAssets.ps1 -Version 1.1.19 -DryRun
pwsh -NoProfile -File scripts/Update-VentoyAssets.ps1 -Version 1.1.19
```

The updater verifies the published archive digest and rejects a release that
does not contain the expected boot and VTOYEFI image paths. It never commits,
pushes, opens a pull request, or publishes a release.

The packaging script copies the official VTOYEFI image, removes the five
non-Secure-Boot payloads `imdisk`, `memdisk`, `7z`, `common_bootmgr.xz`
(Microsoft bootmgr.exe PE metadata 10.0.18362.329), and `common_bcd.xz`, removes
only the nonstandard WinPE WIMBOOT fallback from the staged GRUB config, and
writes `app/src/main/assets/ventoy/ventoy.disk.img`.

The recovered maintenance notes flag the distribution terms of
`common_bootmgr.xz` and `common_bcd.xz` for review. This checkout excludes
both files. Published packages and their recorded recipes remain unchanged.

Both the official and F-Droid source-rebuild paths remove the nonstandard WinPE
WIMBOOT fallback and retain the standard Windows ISO boot path and normal boot
chain. Both zero all unallocated FAT16 clusters with
`scripts/fdroid/fat16_free.py` to clear bytes left by removed FAT directory
entries, and both check assets. Upstream config changes require review. No
physical Windows, WinPE, or Secure Boot test has been performed. This candidate
does not claim that every upstream binary was rebuilt or licence-cleared.

### F-Droid source rebuild

Starting with Ventoy 1.1.19, upstream removed compiled GRUB modules, initrd cpio
archives, and `vtchmod` binaries from the git `INSTALL/` tree. The F-Droid
recipe therefore runs `scripts/build-ventoy-source-artifacts.sh` first to
compile `vtchmod` (five architectures), build the five `ventoy/*.cpio` archives
from `IMG/`, and compile all five Ventoy-patched GRUB 2.04 targets against the
checksum-verified official GNU GRUB 2.04 source tarball
(`https://ftp.gnu.org/gnu/grub/grub-2.04.tar.xz`, SHA-256
`e5292496995ad42dabe843a0192cf2a2c502e7ffcc7479398232b10a472df77d`).
The staged build creates `INSTALL/grub/i386-pc` before upstream GRUB
`install.sh`, stops on installation errors, and fixes a single soft-float check
in the staged GRUB `configure.ac` to compare the CPU/platform pair and exclude
`mips64el-efi`. The generated BIOS core is temporary, and the official
`boot.img` and `core.img` remain the shipped boot files. Our tests build from
the original verified tarball. The corrections apply to builds from this
checkout. For an earlier package, use the recipe and scripts pinned to its
build commit.

Next, the F-Droid recipe extracts and hash-verifies the four pinned x86_64
Secure Boot files from the checked-in image, injects them into the pinned Ventoy
source tree (replacing the unsigned `grubx64_real.efi` built above), and then
runs `scripts/build-ventoy-disk-img.sh`. That script verifies required GRUB
modules and cpio archives are present, writes non-executable compatibility
markers for `tool/mount.exfat-fuse_*` (required by Ventoy's legacy BIOS check
so it does not fail with error 4098), and creates a new FAT16 VTOYEFI image from
`INSTALL/` while stripping:

- `INSTALL/ventoy/imdisk`
- `INSTALL/ventoy/memdisk`
- `INSTALL/ventoy/7z`
- `INSTALL/ventoy/common_bootmgr.xz`
- `INSTALL/ventoy/common_bcd.xz`

The F-Droid source build uses `DEBLOB_FDROID=1` by default for legacy `imdisk`,
`7z`, and `memdisk`. It always excludes `common_bootmgr.xz` and `common_bcd.xz`,
including with `DEBLOB_FDROID=0`.

The source rebuild requires standard Debian build/cross-compiler packages plus
`dosfstools`, `mtools`, `cpio`, and `faketime`. It uses the
project-specific `VENTOID_IMAGE_EPOCH` (default `1735689600`) so FAT directory
timestamps remain reproducible even when the build service injects a different
`SOURCE_DATE_EPOCH`.

**Retains** the x86_64 Secure Boot chain. The recipe extracts and hash-verifies the four firmware-trusted files `EFI/BOOT/BOOTX64.EFI`, `EFI/BOOT/mmx64.efi`, `EFI/BOOT/fbx64.efi`, and `EFI/BOOT/grubx64_real.efi` from the checked-in image, then rebuilds from the pinned Ventoy source. The recipe remains subject to F-Droid scanner, build, and manual review.

`BOOTIA32` Super-UEFIinSecureBoot chain files may remain present for ia32 targets; they are not required for the app's x86_64 Secure Boot marker contract.

## x86_64 Secure Boot chain pins (Ventoy 1.1.19)

App runtime markers (`InstallerAssets.detectSecureBootSupport`):

| Marker | Role |
| --- | --- |
| `BOOTX64.EFI` | UEFI shim (first-stage Secure Boot loader) |
| `mmx64.efi` | MOK Manager (`MokManager` PE from Rocky shim package) |
| `fbx64.efi` | Shim fallback binary (Ventoy-signed companion) |
| `grubx64_real.efi` | Ventoy GRUB payload loaded after shim |

Also shipped:

| Path on VTOYEFI | Role |
| --- | --- |
| `ENROLL_THIS_KEY_IN_MOKMANAGER.cer` | Ventoy CA certificate for first-boot MOK enrollment |

### Rocky Linux 9.8 signed PE artifacts

Upstream Ventoy documents these as taken from Rocky Linux 9.8 x86_64 (`BLOB_List.md`):

| File on VTOYEFI | Size (bytes) | SHA-256 |
| --- | ---: | --- |
| `EFI/BOOT/BOOTX64.EFI` | 1045176 | `1ff3f223c2fcf5b11615d042fcb5674c4651bbbc8505b5b2987d60da0cb65d1a` |
| `EFI/BOOT/mmx64.efi` | 879008 | `1a3687f923d077080fe49feb470e3932c2b1d3fd4c6439123aa0226246a24522` |

| Field | Value |
| --- | --- |
| Distribution | Rocky Linux 9.8 |
| Architecture | x86_64 |
| Upstream project | [rhboot/shim](https://github.com/rhboot/shim) (FLOSS) |
| Ventoy provenance note | `From Rocky Linux 9.8 x86_64 ISO file` (`BLOB_List.md`) |
| Observed PE identity | PE authenticode chain includes Microsoft UEFI CA + Rocky/shim identity strings |
| Observed SBAT (`BOOTX64.EFI`) | `sbat,1,...` / `shim,2` / `grub,3` / `grub.debian,4` |
| Observed SBAT (`mmx64.efi`) | `shim.rocky,3,Rocky Linux,shim,16.1,security@rockylinux.org` |
| License (shim) | BSD-2-Clause, reference in `app/src/main/assets/licenses/shim-COPYRIGHT.txt` (unmodified copy of `shim-16.1/COPYRIGHT` from the source input SRPM) |
| Rebuild policy | **Do not rebuild** these two PE files from source for packaging; rebuilding removes firmware-trusted signatures. Pin the binary hashes above. |

#### Rocky Linux RPM references

The recovered QA record compared Ventoid `EFI/BOOT/BOOTX64.EFI` and `EFI/BOOT/mmx64.efi` byte-for-byte with `boot/efi/EFI/BOOT/BOOTX64.EFI` and `boot/efi/EFI/rocky/mmx64.efi` in the Rocky 9.8 x86_64 binary RPM below, and both files matched. The retained signed files were not rebuilt locally from source.

- Binary RPM (contains the built files)
  https://dl.rockylinux.org/vault/rocky/9.8/BaseOS/x86_64/os/Packages/s/shim-x64-16.1-2.el9.x86_64.rpm
  SHA-256 `9c30b368dbfb8c73c4c38b61e6a9e11e51eb74094c9953d4dfecf8133e562b2b`
- Rocky packaging SRPM (pins `shim-unsigned-x64` 16.1-1.el9 in `shim.rpmmacros`)
  https://dl.rockylinux.org/vault/rocky/9.8/BaseOS/source/tree/Packages/s/shim-16.1-2.el9.src.rpm
  SHA-256 `244f90932602740116cb28645264491a26fc2049afc0b584b6154827a9dc396e`
- Source input SRPM (contains code)
  https://dl.rockylinux.org/vault/rocky/9.8/devel/source/tree/Packages/s/shim-unsigned-x64-16.1-1.el9.src.rpm
  SHA-256 `37ceec38ad2e3d80f7ea62c5329b8270ce9a14045c487e3910c292a2f18291ac`

The source input SRPM includes the shim-16.1 source tarball, spec, and distro inputs. These Rocky references cover `BOOTX64.EFI` and `mmx64.efi` only. They do not cover Ventoy `EFI/BOOT/fbx64.efi` or `EFI/BOOT/grubx64_real.efi`.

### Ventoy companion Secure Boot PE files

| File on VTOYEFI | Size (bytes) | SHA-256 | Origin |
| --- | ---: | --- | --- |
| `EFI/BOOT/fbx64.efi` | 76208 | `417785428a25c5791cc96080bcd838ca71885a50930f43bd7560a43fb18f5aff` | Ventoy-signed shim fallback (`ventoy-shim` SBAT component) |
| `EFI/BOOT/grubx64_real.efi` | 1931696 | `20231a7c41f59b4f7b84952278d9e9d6d8bb3ddad24c290b5351ad3acc657fcf` | Ventoy GRUB build / signed during `ventoy_pack.sh` |
| `ENROLL_THIS_KEY_IN_MOKMANAGER.cer` | 1420 | `8072e285ed57ffd63421beb52d5c27cb5ad70a8d7377b67b358f816f97012e27` | Ventoy MOK enrollment certificate |

First boot on a Secure Boot PC may require enrolling the Ventoy key via MOK Manager (one-time). See upstream: https://www.ventoy.net/

#### Pinned source for `EFI/BOOT/fbx64.efi`

`EFI/BOOT/fbx64.efi` is the Ventoy-signed VtoyShim fallback and is distinct from the Rocky Linux shim files `BOOTX64.EFI` and `mmx64.efi`. Ventoy commit `ddea24e438671d4ce84e2223ae050ad9f5e0766c` builds it using `EDK2/buildedk.sh`, `EDK2/build_shim.sh`, and `EDK2/edk2_mod/edk2-edk2-stable201911/MdeModulePkg/Application/VtoyShim`. The upstream EDK2 base source is `https://codeload.github.com/tianocore/edk2/zip/refs/tags/edk2-stable201911` at commit `bd85bf54c268204c7a698a96f3ccd96cd77952cd` with SHA-256 `c6f691aa91afbaab811a369fe729f61d8e5b58bb5ad79a45446c9ee849c1a60b`.

The recovered QA record describes building an unsigned VtoyShim x64 fallback with Python 3.8.20 and GCC 13.3.0 on Ubuntu 24.04 using BaseTools `make EXTRA_OPTFLAGS="-Wno-error -fcommon"` and `bash build_shim.sh`. Compared with the signed 76208-byte `fbx64.efi`, the `.sbat` and `.reloc` bytes matched while `.text` and `.data` differed. The build was not installed or packaged and was not a Secure Boot test. The shipped signed binary hash in the table above is unchanged.

### Official release image baseline

| Field | Value |
| --- | --- |
| Upstream asset | `ventoy-1.1.19-linux.tar.gz` |
| Upstream archive SHA-256 | `7eaa775fc5ecaef75ee81b5f0e98c976560db8e1d4032190ea8d70144da1e4a9` |
| Embedded image | `ventoy/ventoy.disk.img.xz` → `ventoy.disk.img` |
| Pre-deblob image SHA-256 | `3fa7895d8128cd9965e674c8eeb01737d20e3271ee3f9888e2715840139b6d4f` |
| Shipped image (five payloads and GRUB fallback removed) SHA-256 | see Verified hashes below |

The F-Droid recipe must not ignore the complete image. It extracts and hash-verifies the four required EFI files before replacing the checked-in image with a source-built image.

## Verified hashes

### `app/src/main/assets/boot/boot.img`

- SHA-256: `B57001CEA0D773ECAFBB81C6F96D1FF81B5C93DA3EB10F1B28F52195A382DA2D`

### `app/src/main/assets/boot/core.img`

- SHA-256: `6859CAC8791DDDDF96BAA60B914EFA2EF1A5B2D51C4CE91DC190EFF5FFBCCD23`

### `app/src/main/assets/ventoy/ventoy.disk.img`

- SHA-256: `2D5497EF9B0D3858CF1C8BD0152F7C07D64FB6A743F5A4E38056B3B09865FA7D`

### BusyBox components inside `ventoy.disk.img`

The shipped `ventoy.disk.img` includes `ventoy/ventoy_x86.cpio`. Inside that archive, decompress `ventoy/tool.cpio.xz` to obtain `tool.cpio`. [BusyBox is licensed under GPLv2](https://busybox.net/license.html).

#### BusyBox source tarballs

| Version | Source tarball URL | SHA-256 |
| --- | --- | --- |
| 1.27.1 | https://busybox.net/downloads/busybox-1.27.1.tar.bz2 | `c890ac53fb218eb4c6ad9ed3207a896783b142e6d306f292b8d9bec82af5f936` |
| 1.28.1 | https://busybox.net/downloads/busybox-1.28.1.tar.bz2 | `98fe1d3c311156c597cd5cfa7673bb377dc552b6fa20b5d3834579da3b13652e` |
| 1.30.0 | https://busybox.net/downloads/busybox-1.30.0.tar.bz2 | `9553da068c0a30b1b8b72479908c1ba58672e2be7b535363a88de5e0f7bc04ce` |
| 1.31.0 | https://busybox.net/downloads/busybox-1.31.0.tar.bz2 | `0e4925392fd9f3743cc517e031b68b012b24a63b0cf6c1ff03cce7bb3846cc99` |
| 1.32.0 | https://busybox.net/downloads/busybox-1.32.0.tar.bz2 | `c35d87f1d04b2b153d33c275c2632e40d388a88f19a9e71727e0bbbff51fe689` |

The recovered QA record lists the five SHA-256 digests above. For 1.27.1 and 1.28.1, it reports verifying the OpenPGP-signed SHA-1 release messages against key `C9E9416F76E610DBD09D040F47B70C55ACC9965B` and checking the archives against those messages. For 1.30.0, 1.31.0 and 1.32.0, the record reports checking the published SHA-256 digests.

#### Verified BusyBox file mappings

| Archive path | Official binary URL | Official SHA-256 | Comparison |
| --- | --- | --- | --- |
| `ventoy_x86.cpio:ventoy/busybox/ash` | https://busybox.net/downloads/binaries/1.27.1-i686/busybox_ASH | `44a6274bca580c2758ffc173fc76d18bb855b1fe8dcf70efd9ee75cbd57dee97` | byte-for-byte identical |
| `tool.cpio:tool/ar` | https://busybox.net/downloads/binaries/1.30.0-i686/busybox_AR | `f29b7d81a983c0c85d22496f4a833c18f2528a1b666eb7d47c93084c1ed66ae0` | byte-for-byte identical |
| `tool.cpio:tool/inotifyd` | https://busybox.net/downloads/binaries/1.30.0-i686/busybox_INOTIFYD | `3532162a8695e91a1ed9ddea28b2cb22259a90e93d5d9c4a517b6c36842c686f` | byte-for-byte identical |
| `ventoy_x86.cpio:ventoy/busybox/busybox32.xz` | https://busybox.net/downloads/binaries/1.28.1-defconfig-multiarch/busybox-i686 | `eb9d71657623a0c8c23f7b0d64abfcdefcb45f3ffcd1183a9dc696fb1b6092bd` | byte-for-byte identical after xz decompression |
| `ventoy_x86.cpio:ventoy/busybox/busybox64.xz` | https://busybox.net/downloads/binaries/1.31.0-defconfig-multiarch-musl/busybox-x86_64 | `51fcb60efbdf3e579550e9ab893730df56b33d0cc928a2a6467bd846cdfef7d8` | byte-for-byte identical after xz decompression |

#### BusyBox configuration files

| Configuration file | URL | SHA-256 |
| --- | --- | --- |
| BusyBox 1.27.1 i686 config | https://busybox.net/downloads/binaries/1.27.1-i686/config | `558e1937df73e22f3c28b070a4a3e8d62d7c920ee5e7bd07e6c2285f490fb835` |
| BusyBox 1.30.0 i686 config | https://busybox.net/downloads/binaries/1.30.0-i686/config | `79161bdefe5199ddee8a624bd6bd128ac284066a64982f2121bd3532ff639a09` |
| BusyBox 1.28.1 defconfig-multiarch build-cross.sh | https://busybox.net/downloads/binaries/1.28.1-defconfig-multiarch/build-cross.sh | `dd8bb7240716e812796c06ce8aae315bbcf082fdcf2db9432b3d5efc9d61d2d8` |
| BusyBox 1.31.0 defconfig-multiarch-musl build-cross.sh | https://busybox.net/downloads/binaries/1.31.0-defconfig-multiarch-musl/build-cross.sh | `dd8bb7240716e812796c06ce8aae315bbcf082fdcf2db9432b3d5efc9d61d2d8` |

#### BusyBox limitations

Only the five files listed above have a verified byte-identical match. The ARM64 and MIPS64 archives `busyboxaa64.xz` and `busyboxm64e.xz` show only BusyBox 1.32.0 in their banners, with no exact full build configurations or independent rebuild confirmed. Other binaries in the image are not attributed here, and these matches do not establish complete source or license evidence for all bundled binaries.

## Source access and attribution

Offline license and source attribution is bundled in
`app/src/main/assets/licenses/SOURCES.txt`. The complete Ventoy 1.1.19
upstream `License/` reference set is in
`app/src/main/assets/licenses/Ventoy-NOTICES.txt` and Apache License 2.0 is in
`app/src/main/assets/licenses/Apache-2.0.txt`. Upstream sources, build
instructions, and component attribution are linked at the pinned Ventoy commit
`ddea24e438671d4ce84e2223ae050ad9f5e0766c`. The APK ships `boot.img`,
`core.img`, and the sanitized `ventoy.disk.img` described above. The F-Droid
rebuild retains the four x86_64 Secure Boot files from the checked-in image,
rebuilds selected components from the pinned Ventoy source, and regenerates the
FAT image. Remaining upstream code may still include binaries. Hash checks
confirm pinned files only and cannot by themselves establish that the
corresponding sources match retained upstream binaries, including signed
components. This candidate does not claim that every upstream binary was
rebuilt or licence-cleared. See `SOURCES.txt` for source links.

## Maintenance rule

If any bundled boot asset changes, update this file and regenerate `app/src/main/assets/ventoy/ventoy.disk.img.sha256` in the same commit.
