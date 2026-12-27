# Ventoid 1.1.0

Ventoid 1.1.0 adds an in-app **Copy ISO** tab and improves USB diagnostics and first-boot guidance. **You only need to update the app.** Existing Ventoy drives need no reformat.

## What changed

- **Copy ISO tab:** copy an ISO or other bootable image to the large Ventoy data partition using the Android document picker. Readback verification is opt-in, and you can enter an optional expected SHA-256. Picked locations stay in memory only; Ventoid never takes persistable URI permissions.
- **Setup preferences (#51):** Ventoid remembers the last valid partition scheme and reserved space across app restarts. No USB permission is granted and no operation starts on launch.
- **Diagnostics:** USB device identifiers are shown as hexadecimal `VID:PID` values, and the report includes USB transport details.
- **Guidance:** Help now includes trust and verification details, and MBR versus GPT guidance warns when a drive exceeds 2 TiB.

Ventoy stays at 1.1.19. Existing USB drives need no reformat or Ventoy update for this app release; use **Inspect drive** and **Update Ventoy** on an existing drive when you want to refresh its Ventoy files.

## Update

Use the same channel you used to install Ventoid. GitHub and F-Droid sign their apps with different keys.

- [F-Droid](https://f-droid.org/packages/com.ventoid.app/) is recommended for new installations. Updates appear after F-Droid completes its own build.
- [Download Ventoid_1.1.0.apk](https://github.com/GPLaider/Ventoid/releases/download/v1.1.0/Ventoid_1.1.0.apk) for existing GitHub installations.
