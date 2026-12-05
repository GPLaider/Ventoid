# Bundled Asset Provenance

These bundled boot assets are treated as release-critical inputs and are verified at runtime before installation starts.

## Source baseline

- Upstream project: `ventoy/Ventoy`
- Upstream version: `1.1.19`
- Upstream tag commit: `ddea24e438671d4ce84e2223ae050ad9f5e0766c`
- Packaging note:
  - `boot.img` and `core.img` are documented in `app/src/main/assets/boot/README.txt`
  - `ventoy.disk.img` is the Ventoy 1.1.19 official VTOYEFI partition image (from `ventoy-1.1.19-linux.tar.gz` → `ventoy/ventoy.disk.img.xz`), with non-Secure-Boot prebuilt blobs removed (`imdisk`, `memdisk`, `7z`). The x86_64 Secure Boot chain is retained.

## Packaging `ventoy.disk.img`

The shipped 32 MiB Ventoy EFI partition image is packaged from the verified
official release image without root privileges:

```sh
export VENTOY_RELEASE_DIR=/path/to/ventoy-1.1.19
bash scripts/package-official-ventoy-disk-img.sh
```

Required host tools:

- `mtools` for `mdel` and `mdeltree`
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

The packaging script copies the official VTOYEFI image, removes the three
non-Secure-Boot payloads listed below, and writes the result to
`app/src/main/assets/ventoy/ventoy.disk.img`.

### F-Droid source rebuild

Starting with Ventoy 1.1.19, upstream removed compiled GRUB modules, initrd cpio
archives, and `vtchmod` binaries from the git `INSTALL/` tree. The F-Droid
recipe therefore runs `scripts/build-ventoy-source-artifacts.sh` first to
compile `vtchmod` (five architectures), build the five `ventoy/*.cpio` archives
from `IMG/`, and compile all five Ventoy-patched GRUB 2.04 targets against the
checksum-verified official GNU GRUB 2.04 source tarball
(`https://ftp.gnu.org/gnu/grub/grub-2.04.tar.xz`, SHA-256
`e5292496995ad42dabe843a0192cf2a2c502e7ffcc7479398232b10a472df77d`).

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

The source rebuild requires standard Debian build/cross-compiler packages plus
`dosfstools`, `mtools`, `cpio`, and `faketime`. It uses the
project-specific `VENTOID_IMAGE_EPOCH` (default `1735689600`) so FAT directory
timestamps remain reproducible even when the build service injects a different
`SOURCE_DATE_EPOCH`.

**Retains** the x86_64 Secure Boot chain. The F-Droid recipe extracts only these four firmware-trusted files from the checked-in image, verifies their exact hashes, then rebuilds the image from the pinned Ventoy source. The recipe remains subject to F-Droid scanner, build, and manual review.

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
| License (shim) | BSD-2-Clause (upstream shim; see Rocky/shim packaging) |
| Corresponding source | Rocky Linux 9.8 `shim` / `shim-unsigned` package sources from Rocky build system; upstream https://github.com/rhboot/shim |
| Rebuild policy | **Do not rebuild** these two PE files from source for packaging; rebuilding removes firmware-trusted signatures. Pin the binary hashes above. |

### Ventoy companion Secure Boot PE files

| File on VTOYEFI | Size (bytes) | SHA-256 | Origin |
| --- | ---: | --- | --- |
| `EFI/BOOT/fbx64.efi` | 76208 | `417785428a25c5791cc96080bcd838ca71885a50930f43bd7560a43fb18f5aff` | Ventoy-signed shim fallback (`ventoy-shim` SBAT component) |
| `EFI/BOOT/grubx64_real.efi` | 1931696 | `20231a7c41f59b4f7b84952278d9e9d6d8bb3ddad24c290b5351ad3acc657fcf` | Ventoy GRUB build / signed during `ventoy_pack.sh` |
| `ENROLL_THIS_KEY_IN_MOKMANAGER.cer` | 1420 | `8072e285ed57ffd63421beb52d5c27cb5ad70a8d7377b67b358f816f97012e27` | Ventoy MOK enrollment certificate |

First boot on a Secure Boot PC may require enrolling the Ventoy key via MOK Manager (one-time). See upstream: https://www.ventoy.net/

### Official release image baseline

| Field | Value |
| --- | --- |
| Upstream asset | `ventoy-1.1.19-linux.tar.gz` |
| Upstream archive SHA-256 | `7eaa775fc5ecaef75ee81b5f0e98c976560db8e1d4032190ea8d70144da1e4a9` |
| Embedded image | `ventoy/ventoy.disk.img.xz` → `ventoy.disk.img` |
| Pre-deblob image SHA-256 | `3fa7895d8128cd9965e674c8eeb01737d20e3271ee3f9888e2715840139b6d4f` |
| Shipped image (imdisk/memdisk/7z removed) SHA-256 | see Verified hashes below |

The F-Droid recipe must not ignore the complete image. It extracts and hash-verifies the four required EFI files before replacing the checked-in image with a source-built image.

## Verified hashes

### `app/src/main/assets/boot/boot.img`

- SHA-256: `B57001CEA0D773ECAFBB81C6F96D1FF81B5C93DA3EB10F1B28F52195A382DA2D`

### `app/src/main/assets/boot/core.img`

- SHA-256: `6859CAC8791DDDDF96BAA60B914EFA2EF1A5B2D51C4CE91DC190EFF5FFBCCD23`

### `app/src/main/assets/ventoy/ventoy.disk.img`

- SHA-256: `37F0A0A222E8F96CC0ED19D86A0566DE9DC7F50B5AF262EBE6015F838F8073A7`

## Maintenance rule

If any bundled boot asset changes, update this file and regenerate `app/src/main/assets/ventoy/ventoy.disk.img.sha256` in the same commit.
