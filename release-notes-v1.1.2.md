# Ventoid 1.1.2

**Update the app only.** Ventoy stays at 1.1.19. Existing drives need no reformat or Ventoy update.

## What changed

- **Copy ISO** checks the unpacked file's size and SHA-256 to identify the standard Memtest86+ 9.20 x86-64 ISO, even if you renamed it. If the check succeeds, the app warns you at selection and confirmation. If the document provider prevents this initial check, the warning may appear only after a successful copy. You can still copy the ISO.
- Small image sizes now display in appropriate units in the selection and confirmation screens.

## Booting Memtest86+ on Legacy BIOS

The standard image still fails in Ventoy normal mode under QEMU Legacy BIOS. It ran under UEFI. For Legacy BIOS, download [Linux ISO w/ GRUB (64 bits)](https://memtest.org/download/v9.20/mt86plus_9.20_x86_64.grub.iso.zip), extract `grub-memtest.iso` and copy it to the data partition. Choose **Boot in normal mode** in Ventoy, then select the first entry in the ISO's GRUB menu.

The GRUB edition reached the testing screen under both SeaBIOS and OVMF. See the [boot comparison](https://github.com/GPLaider/Ventoid/blob/v1.1.2/docs/MEMTEST_920_BIOS.md). Physical USB/OTG, Secure Boot enforcement and a full memory test were outside this verification. A slow document provider can delay selection during the image check.

## Install or update

Use the same channel as your existing installation. F-Droid and GitHub builds have different signing keys.

- [F-Droid](https://f-droid.org/packages/com.ventoid.app/) is recommended for new installations. Updates follow F-Droid's own review and build schedule.
- [Download Ventoid_1.1.2.apk](https://github.com/GPLaider/Ventoid/releases/download/v1.1.2/Ventoid_1.1.2.apk) for GitHub installations.
- [Android App Bundle](https://github.com/GPLaider/Ventoid/releases/download/v1.1.2/Ventoid_1.1.2.aab) · [SHA-256 checksums](https://github.com/GPLaider/Ventoid/releases/download/v1.1.2/SHA256SUMS.txt)

Ventoid is an independent Android tool. It works offline and does not download ISOs. Preparing a USB drive can erase its contents. Back up important data before writing.
