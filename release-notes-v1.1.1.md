# Ventoid 1.1.1

Ventoid 1.1.1 is a hardening release for the in-app **Copy ISO** tab and remote verification. **You only need to update the app.** Existing Ventoy drives need no reformat.

## What changed

- **Background copy permissions:** the read-only source grant and destination tree read/write/prefix grants are forwarded separately with the copy service start so background copies keep access if the Activity finishes or is recreated. Picked locations still stay in memory only; Ventoid never takes persistable URI permissions.
- **Stale picker results:** older source or destination inspections can no longer overwrite a newer selection, and a failed inspection clears its stale selection and summary.
- **Partial file disclosure:** every copy failure now reports when a `.ventoid-part` partial file could not be removed. Verification failures and other copy errors now share the same leftover disclosure as cancellation.
- **Diagnostics privacy:** new copy logs record only non-sensitive metadata (size and verification flags). Diagnostics export omits copy status details and redacts legacy 1.1.0 copy filenames and `content://` URIs from the log tail, and Ventoid's own SAF errors use generic wording. On-screen leftover failure notices still name the uncleaned `.ventoid-part` file locally so you can delete it, and provider I/O error text may still appear on screen.
- **Temporary filename accuracy:** Ventoid queries the actual name created by the document provider, so cleanup targets the real temporary file.
- **Remote verifier:** the disposable F-Droid metadata preparation now removes a committed current-version build stanza only from its temporary copy.

Ventoy stays at 1.1.19. Existing USB drives need no reformat or Ventoy update for this app release.

## Update

Use the same channel you used to install Ventoid. GitHub and F-Droid sign their apps with different keys.

- [F-Droid](https://f-droid.org/packages/com.ventoid.app/) is recommended for new installations. Updates appear after F-Droid completes its own build.
- [Download Ventoid_1.1.1.apk](https://github.com/GPLaider/Ventoid/releases/download/v1.1.1/Ventoid_1.1.1.apk) for existing GitHub installations.
