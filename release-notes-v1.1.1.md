# Ventoid 1.1.1

Ventoid 1.1.1 is a hardening release for the in-app **Copy ISO** tab and remote verification. **You only need to update the app.** Existing Ventoy drives need no reformat.

## What changed

- **Background copy permissions:** temporary SAF read/write URI grants are forwarded with the copy service start so a copy keeps access if the Activity finishes or is recreated. Picked locations still stay in memory only; Ventoid never takes persistable URI permissions.
- **Stale picker results:** older source or destination inspections can no longer overwrite a newer selection, and a failed inspection clears its stale selection and summary.
- **Partial file disclosure:** every copy failure now reports when a `.ventoid-part` partial file could not be removed. Verification failures and other copy errors now share the same leftover disclosure as cancellation.
- **Diagnostics privacy:** copy logs keep only non-sensitive metadata such as size and verification flags, and error messages use generic wording instead of raw filenames or SAF URIs.
- **Temporary filename accuracy:** Ventoid queries the actual name created by the document provider, so cleanup targets the real temporary file.
- **Remote verifier:** the disposable F-Droid metadata preparation now removes a committed current-version build stanza only from its temporary copy.

Ventoy stays at 1.1.19. Existing USB drives need no reformat or Ventoy update for this app release.

## Update

Use the same channel you used to install Ventoid. GitHub and F-Droid sign their apps with different keys.

- [F-Droid](https://f-droid.org/packages/com.ventoid.app/) is recommended for new installations. Updates appear after F-Droid completes its own build.
- [Download Ventoid_1.1.1.apk](https://github.com/GPLaider/Ventoid/releases/download/v1.1.1/Ventoid_1.1.1.apk) for existing GitHub installations.
