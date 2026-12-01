# Ventoid 0.4.2

Ventoid 0.4.2 adds a searchable boot image list and a Traditional Chinese
(Taiwan) translation contributed by @monarchsofchaos004-gif in PR #26.
It bundles Ventoy 1.1.18.

## What's changed

- After inspecting an exFAT drive, open **Browse images** to see image paths and
  sizes. Search by filename or folder path to distinguish images with the same
  name in different folders.
- The browser includes every image the scan finds. Ventoid flags incomplete
  results when it reaches the directory entry or folder depth limit.
- macOS source builds can verify the pinned AAPT2 dependency and run the Gradle
  wrapper directly.

## Install

F-Droid is the recommended install path. [Ventoid on F-Droid](https://f-droid.org/packages/com.ventoid.app/)

GitHub direct downloads are `Ventoid_0.4.2.apk` and `Ventoid_0.4.2.aab`. Update
through the same distribution channel used for your current installation so
Android can verify the signing identity.

## Compatibility

Image inspection uses supported filename extensions on exFAT drives. Boot
compatibility depends on the image and the target computer's firmware.
Preparing a USB drive erases the selected device, so back up its files first.
