# Memtest86+ 9.20 x86-64 on Legacy BIOS

For Legacy BIOS, extract `grub-memtest.iso` from the official
[Linux ISO w/ GRUB (64 bits)](https://memtest.org/download/v9.20/mt86plus_9.20_x86_64.grub.iso.zip).
Choose **Boot in normal mode** in Ventoy and start the first entry in the
GRUB menu inside the ISO. Repartitioning the drive did not resolve the
standard ISO failure.

## Evidence

Each cell counts boots that reached the Memtest86+ 9.20 testing screen.
Both ISOs used the same destination name (`memtest.iso`) on separate disk
copies. Disk boots used Ventoy normal mode.

| Boot path | Standard BIOS | Standard UEFI | GRUB BIOS | GRUB UEFI |
| --- | ---: | ---: | ---: | ---: |
| Direct virtual CD | 1/1 | 1/1 | 1/1 | 1/1 |
| Official Ventoy 1.1.19, MBR and GPT | 0/2 | 2/2 | 2/2 | 2/2 |
| Ventoid v0.4.1, v0.4.2, v1.0.2 and v1.1.0, MBR and GPT | 0/8 | 8/8 | 8/8 | 8/8 |
| Ventoid `e012cf8`, new and updated MBR and GPT | 0/4 | 4/4 | 4/4 | 4/4 |
| Ventoid with the Copy ISO warning, same four layouts | 0/4 | 4/4 | 4/4 | 4/4 |

QEMU 11.1.4 used the x86-64 PC machine, TCG, 384 MiB RAM, SeaBIOS or OVMF,
snapshots and no network. The official installer ran inside a VM against
blank 64 MiB disk images. Ventoid images came from each revision’s
`QemuDiskImageTest`. The update used v0.4.1 assets (Ventoy 1.1.18) and the
bundled Ventoy 1.1.19. The app and vendor trees at `e012cf8` match v1.1.1.
All failures in the table reached the Ventoy menu and then “No bootable device”.
The test did not cover physical firmware, Secure Boot enforcement or a full memory pass.

For comparison, Memtest86+ 9.00 x86-64 had the same outcome on direct CD,
official Ventoy 1.1.19 MBR and Ventoid `e012cf8` MBR. Its standard ISO has
the same file name and byte count as the 9.20 ISO, with a different SHA-256.
The app limits the 9.20 warning to the exact image below.

## Why the boot path matters

`xorriso -indev IMAGE.iso -report_el_torito plain` shows a BIOS floppy-emulation
entry (`fd1.4`, media type `0x02`) for the standard ISO, and a no-emulation entry
(`0x00`) for the GRUB edition. Both UEFI entries use no emulation.
Ventoy 1.1.19’s [BIOS loader](https://github.com/ventoy/Ventoy/blob/ddea24e438671d4ce84e2223ae050ad9f5e0766c/IPXE/ipxe_mod_code/ipxe-3fe683e/src/arch/x86/interface/pcbios/ventoy_int13.c#L1334-L1348)
rejects El Torito entries requiring emulation. Its [MBR fallback](https://github.com/ventoy/Ventoy/blob/ddea24e438671d4ce84e2223ae050ad9f5e0766c/IPXE/ipxe_mod_code/ipxe-3fe683e/src/arch/x86/interface/pcbios/ventoy_int13.c#L1261-L1277)
checks the [supplied boot catalog sector](https://github.com/ventoy/Ventoy/blob/ddea24e438671d4ce84e2223ae050ad9f5e0766c/GRUB2/MOD_SRC/grub-2.04/grub-core/ventoy/ventoy_linux.c#L1754-L1763),
which lacks the required signature.
As a control, changing only the GRUB ISO’s BIOS media byte from `0x00` to
`0x02` in a disposable copy reproduced the failure on both official Ventoy
and Ventoid MBR images.

The [automatic Memdisk rule](https://github.com/ventoy/Ventoy/blob/ddea24e438671d4ce84e2223ae050ad9f5e0766c/INSTALL/grub/grub.cfg#L1539-L1570)
checks the ISO [data preparer](https://github.com/ventoy/Ventoy/blob/ddea24e438671d4ce84e2223ae050ad9f5e0766c/GRUB2/MOD_SRC/grub-2.04/grub-core/ventoy/ventoy_cmd.c#L6136-L6198).
These two images identify the preparer as XORRISO. Explicit Memdisk mode
started the standard ISO on official Ventoy 1.1.19 MBR. Ventoid
[omits the prebuilt Memdisk payload](../ASSET_PROVENANCE.md) and returned to
the menu. Selecting Ventoy’s GRUB2 mode on the standard ISO also returned to
the menu in both MBR tests.

## Copy ISO regression check

Verify the downloaded ZIPs against the [published SHA-256 list](https://memtest.org/download/v9.20/sha256sum.txt),
then extract them. The following hashes are for the **unpacked** files.

| Image | Bytes | SHA-256 |
| --- | ---: | --- |
| `memtest.iso` | 6,256,640 | `7ae9da32c9bf42bc9eb6fe53c5137e3619d9e2618d42a11f601ea4af25c7e555` |
| `grub-memtest.iso` | 20,295,680 | `8a8e257b37cf5983c913006a268ede5b0ed144fe356e7bf807398c7b2bea8390` |

Select a renamed standard ISO in **Copy ISO**. The selection and confirmation
should explain the BIOS limitation and the GRUB alternative without blocking
the copy. Select the GRUB ISO named `memtest.iso` or unrelated data of the
standard ISO’s size. The warning should disappear. The picker only probes
files matching the known size. It streams at most 6,256,641 bytes, including
an end-of-file check, on the IO thread. If the probe fails and the copy
succeeds, the copied byte count and source SHA-256 determine the advice.
