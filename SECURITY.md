# Security Policy

Ventoid writes directly to selected USB mass-storage devices. Security reports should focus on behavior that could affect user devices, data, or trust in published builds.

## Supported Versions

Only the latest released version is actively maintained.

| Version | Supported |
| --- | --- |
| 1.1.3 | Yes |
| 1.1.2 | No |
| 1.1.1 | No |
| 1.1.0 | No |
| 1.0.2 | No |
| 1.0.1 | No |
| 1.0.0 | No |
| 0.4.2 | No |
| 0.4.1 | No |
| Older releases | No |

F-Droid builds are produced from source and signed by F-Droid. GitHub APKs are signed separately by this project.

## Reporting a Vulnerability

Do not post exploit details, private files, signing material, or destructive proof-of-concept steps in a public issue.

GitHub Private Vulnerability Reporting is enabled on this repository. Please submit sensitive reports privately through:

- **Private Security Advisory:** https://github.com/GPLaider/Ventoid/security/advisories/new

If that flow is unavailable, open a minimal public issue stating that a security report is available and include only:

- affected Ventoid version
- install source, such as F-Droid or GitHub APK
- Android version and device model
- short impact summary without exploit details

I will respond with the safest next contact path. For architecture trust boundaries and mitigations, see [docs/THREAT_MODEL.md](docs/THREAT_MODEL.md).

## Scope

In scope:

- unintended writes to a drive other than the selected USB target
- bypasses of user confirmation before destructive USB writes
- bundled asset integrity problems
- release-signing or source-build mismatch reports
- crashes that expose private data

Out of scope:

- lost data after intentionally selecting and confirming the target USB drive
- unsupported Android ROM or kernel USB host behavior without a Ventoid-side bug
- requests to add closed-source binaries or prebuilt formatters
