# Ventoid Governance

## Maintainer Model

Ventoid is maintained as a single-maintainer free software project by **GPLaider**. Decisions regarding architecture, release readiness, F-Droid compliance, and project roadmap are made by the maintainer, with transparent public discussion in GitHub Issues and Pull Requests.

## Non-Negotiable Project Principles

All changes merged into Ventoid must preserve these core commitments:

1. **Copyleft license:** Source code remains licensed under `GPL-3.0-only` ([LICENSE](LICENSE)).
2. **Offline and privacy-first:** No ads, no analytics, no telemetry, and no network dependency for normal app operation.
3. **F-Droid source-build compatibility:** Every release must remain buildable from source with documented, verifiable asset provenance ([FDROID.md](FDROID.md), [ASSET_PROVENANCE.md](ASSET_PROVENANCE.md)).
4. **Conservative USB safety:** Destructive block-device operations must remain explicit, confirmed, and covered by verification tests.

## Contributions and Review

Contributions are welcome from everyone regardless of tooling (see [CONTRIBUTING.md](CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)).

- Changes land through focused pull requests targeting `master` that pass automated verification (`Android Verify`, `workflow-lint`, `Dependency Review`, and `CodeQL`).
- Disk-writing changes require explicit tests covering data preservation, pre-write rejection cases, and documented verification boundaries (memory driver, QEMU, or physical hardware).
- The maintainer reviews and validates all pull requests before merge.

## Security and Releases

- Security reports are handled privately through GitHub Private Vulnerability Reporting as documented in [SECURITY.md](SECURITY.md) and guided by [docs/THREAT_MODEL.md](docs/THREAT_MODEL.md).
- Tagged releases follow [RELEASE.md](RELEASE.md). Published tags and F-Droid build stanzas are immutable; GitHub Release artifacts include SHA-256 checksums and SLSA build provenance attestations.
