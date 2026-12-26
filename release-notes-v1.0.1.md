# Ventoid 1.0.1

This update fixes a crash that could occur on phones with limited memory when opening Ventoid or rotating the screen. **You only need to update the app.** Existing USB drives can stay as they are.

## What changed

The Secure Boot status check now reads the bundled 32 MiB image in 64 KiB chunks and still verifies its SHA-256 digest. Once the check completes, Ventoid reuses the result until the app process exits.

Ventoy 1.1.19, libusboid, the USB layout, and write verification are unchanged. Physical OTG compatibility and Secure Boot enforcement still depend on the hardware.

## Update

Use the same channel you used to install Ventoid. GitHub and F-Droid sign their apps with different keys.

- [F-Droid](https://f-droid.org/packages/com.ventoid.app/) is recommended for new installations. Updates appear after F-Droid completes its own build.
- [Download Ventoid_1.0.1.apk](https://github.com/GPLaider/Ventoid/releases/download/v1.0.1/Ventoid_1.0.1.apk) for existing GitHub installations.
