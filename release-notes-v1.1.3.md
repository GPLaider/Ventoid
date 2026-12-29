# Ventoid 1.1.3

Ventoid now checks more of the drive layout before writing and helps you find the data partition after a successful write. **Updating the app leaves your USB drive untouched.** Ventoy stays at 1.1.19. Working drives need no reformat.

## What changed

- On drives larger than 2 TiB, the erase dialog asks you to confirm GPT for that installation. Your saved layout stays the same.
- MBR detection now requires the `VTOYEFI` volume label. Before writing, Ventoid checks whether another partition overlaps the boot areas it will update. On GPT drives, it also checks partition bounds and the declared backup location. If a drive fails inspection, back up the data and check the partition layout before trying again.
- After verification, use **Open Files** or follow the steps to reconnect the drive. The app keeps a local summary of the last successful preparation. Offline guides cover first boot and key enrollment. You can save or share a long diagnostic report without scrolling to the end.
- The bundled Ventoy image removes the optional WinPE WIMBOOT fallback and its two helper files. The standard Windows ISO path remains. To apply the revised image to a compatible drive, back it up, inspect it and use **Update**. For an existing 1.1.19 installation, the button reads **Repair Ventoy**.

## Install or update

Stay on your existing channel. F-Droid and GitHub use different signing keys, so Android may reject an in-place update between them.

- [F-Droid](https://f-droid.org/packages/com.ventoid.app/) is recommended for new installations. Updates follow F-Droid's own review and build schedule.
- [Download Ventoid_1.1.3.apk](https://github.com/GPLaider/Ventoid/releases/download/v1.1.3/Ventoid_1.1.3.apk) for GitHub installations and testing.
- [Android App Bundle](https://github.com/GPLaider/Ventoid/releases/download/v1.1.3/Ventoid_1.1.3.aab) · [SHA-256 checksums](https://github.com/GPLaider/Ventoid/releases/download/v1.1.3/SHA256SUMS.txt)

## USB safety and boot compatibility

Ventoid is an independent, offline Android app. Bring your own ISO files and use a USB mass-storage drive visible over Android USB host/OTG. **Check the target and back up important files before writing.** Installation erases the drive. Use a reliable adapter or powered hub and copy large ISOs to the exFAT data partition.

Ventoid does not block Legacy BIOS boot. Under QEMU, the Ventoy menu opened with SeaBIOS and OVMF on both MBR and GPT. The standard Memtest86+ 9.20 x86-64 ISO still failed in Ventoy normal mode under SeaBIOS. For Legacy BIOS, use the [GRUB edition](https://github.com/GPLaider/Ventoid/blob/v1.1.3/docs/MEMTEST_920_BIOS.md). The Copy ISO warning allows you to continue.

Boot results depend on firmware, Secure Boot settings and the image. Physical OTG, Windows and WinPE boot, and Secure Boot enforcement remain unverified for this release.
