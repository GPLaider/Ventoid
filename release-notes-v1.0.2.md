# Ventoid 1.0.2

This update fixes a failure to open some USB drives that refused the initial reset in 1.0.0 and 1.0.1 with `MASS_STORAGE_RESET result=-1` before any write. **You only need to update the app.** A working USB drive needs no reformat.

## What changed

On the default USB BOT alternate setting 0 and LUN 0, Ventoid first checks readiness and reads capacity. SCSI error recovery, the pre-write cache check, and write verification are unchanged.

A failed preflight no longer suggests that a partition was written, and the erase-and-install action is clearly labeled. Ventoy stays at 1.1.19.

## Before updating a Ventoy drive

For an existing Ventoy drive, back up important files first, then select **Inspect drive** and **Update Ventoy**. Avoid **Erase and install**, which deletes data.

## Update

Use the same channel you used to install Ventoid. GitHub and F-Droid sign their apps with different keys.

- [F-Droid](https://f-droid.org/packages/com.ventoid.app/) is recommended for new installations. Updates appear after F-Droid completes its own build.
- [Download Ventoid_1.0.2.apk](https://github.com/GPLaider/Ventoid/releases/download/v1.0.2/Ventoid_1.0.2.apk) for existing GitHub installations.
