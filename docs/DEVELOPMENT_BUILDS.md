# Development builds and USB regression checks

Use JDK 17, the repository Gradle wrapper and Android SDK 35. The normal
app bundles the verified Ventoy images and supports preparation, inspection,
updates and Copy ISO. Its package name and release tasks stay unchanged.

## Debug applications

Two recovered prototypes have separate application IDs. A single Gradle
invocation may select one trial. Selecting both fails configuration. Neither
trial has release tasks. All three debug builds use the same output filenames,
so save a copy before switching builds. Use expendable drives with backups
for device tests. Each build can write to a drive.

| Build option | Application ID | Available operations |
| --- | --- | --- |
| Default | `com.ventoid.app` | Full bundled workflow |
| `-PventoidLocalPackage=true` | `com.ventoid.app.localpackage` | Inspect and copy files. Preparation and updates require a verified offline import. |
| `-PventoidUpdateOnly=true` | `com.ventoid.app.updatetrial` | Inspect, then confirm an update or repair of a known Ventoy installation. |

```sh
./gradlew -PventoidLocalPackage=true :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
python3 scripts/check_android_package.py --local-package app/build/outputs/apk/debug/app-debug.apk
./gradlew -PventoidUpdateOnly=true :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
python3 scripts/check_android_package.py app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease :app:bundleRelease
python3 scripts/check_android_package.py app/build/outputs/apk/release/*.apk app/build/outputs/bundle/release/*.aab
```

The local import accepts the unmodified [Ventoy 1.1.19 release](https://github.com/ventoy/Ventoy/releases/tag/v1.1.19)
Windows ZIP or Linux tar.gz. Select it in the system document picker. Only a
tap on the release link opens a browser. Ventoid has no Internet permission.
It checks the size and SHA-256 of the complete file before decoding, checks
the three images and applies the [payload cleanup](../ASSET_PROVENANCE.md).
An atomic file in app-private storage outside Android backups holds the
verified images. A failed import leaves the previous package in place.
Removing it affects only this app. Writing and package changes are mutually
exclusive, including during USB permission and erase confirmation.

The update trial uses bundled files. It matches the device connection and
rechecks the capacity, versions, layout and write boundaries after opening
the drive. It refuses unknown versions and downgrades. It cannot prepare a
new drive or start a file copy. All builds check for the VTOYEFI FAT label on
MBR drives and the VTOYEFI partition name on GPT drives. Updates stop if a
write could cross a partition boundary, overwrite another partition or overlap
the GPT. An inconsistent GPT backup location also prevents updates.

## Test inputs

By default, `./gradlew :app:testDebugUnitTest` reads the bundled images.
Run these optional paths with local fixtures. Keep raw archives outside
the checkout.

- `VENTOID_TEST_ARCHIVE` selects a pinned Windows or Linux archive for
  installer and importer tests. `VENTOID_TEST_RAW_EFI` points to the original
  decompressed upstream `ventoy.disk.img` for the cleanup test.
- `VENTOID_TEST_SYNTHETIC=true` selects a generated nonbootable fixture
  for host tests. It cannot be combined with the archive or boot image
  output. Use real assets for firmware tests.
- `-PventoidPreviousAssets` points to a directory with `boot.img`, `core.img`
  and `ventoy.disk.img` from a previous release. This also exercises a sparse
  MBR update with data and reserved-sector markers. Without a
  previous release, the QEMU update fixtures simulate an older version.
- `-PventoidIsoQaImage` creates a new 12 GiB sparse GPT file. Its name must
  be `ventoy-iso.img`. The four smaller QEMU outputs can replace files.
  Use a fresh directory on a filesystem that supports sparse files.

```sh
work=$(mktemp -d)
mkdir "$work/previous"
git show v0.4.1:app/src/main/assets/boot/boot.img > "$work/previous/boot.img"
git show v0.4.1:app/src/main/assets/boot/core.img > "$work/previous/core.img"
git show v0.4.1:app/src/main/assets/ventoy/ventoy.disk.img > "$work/previous/ventoy.disk.img"
./gradlew :app:testDebugUnitTest \
  -PventoidPreviousAssets="$work/previous" \
  -PventoidQemuImage="$work/install-mbr.img" \
  -PventoidQemuImageGpt="$work/install-gpt.img" \
  -PventoidQemuImageUpdated="$work/update-mbr.img" \
  -PventoidQemuImageUpdatedGpt="$work/update-gpt.img" \
  -PventoidIsoQaImage="$work/ventoy-iso.img"
```

Use `--rerun-tasks` if recreating an output at an unchanged path. Boot a
copy or a QEMU snapshot of each image with SeaBIOS and OVMF. Record menu
entry, guest startup and Secure Boot enforcement separately. The
[Memtest86+ comparison](MEMTEST_920_BIOS.md) documents a guest-specific
BIOS limitation. Android only identifies a matching ISO and keeps Copy ISO
available. The [physical OTG checklist](OTG_VALIDATION_MATRIX.md) covers
the separate hardware checks.

## Build tool updates

The `android-tooling` bundle in `gradle/libs.versions.toml` sets minimum
versions for transitive dependencies of the Gradle plugins, Android Lint
and the Unified Test Platform (UTP). Lint resolves its own classpath.
Check the UTP configuration names and D8's Kotlin metadata support when
upgrading the Android Gradle plugin. Remove constraints as upstream tools
adopt compatible versions. The Kotlin runtime has its own version pin.

Refresh locks and verification metadata from the standard build. Start
with an empty Gradle user home so that parent POMs and imported BOMs are
resolved again. Check new hashes against the publishing repositories and
keep the Linux, macOS and Windows AAPT2 classifiers in sync with Google
Maven. Gradle retains obsolete checksums across updates. Confirm that old
artifacts are unused before removing their entries.

```sh
GRADLE_USER_HOME="$(mktemp -d)" ./gradlew --no-configuration-cache \
  --write-locks --write-verification-metadata sha256 \
  :app:dependencies :libusboid-android:dependencies :libusboid-core:dependencies \
  :libusboid-core:test :libusboid-android:testDebugUnitTest :libusboid-android:lintRelease \
  :app:testDebugUnitTest :app:lintRelease :app:assembleRelease :app:bundleRelease \
  :app:assembleDebug :app:assembleDebugAndroidTest
```

Compare `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`
before and after the update. Run the standard checks and both debug trials
with a fresh cache, strict verification and no write flags.

## Integration scope

The recovered USB safety, remount, diagnostics and packaging changes use
the current USB engine, copy permissions and privacy rules. Existing drive
preferences and the reset-refusing drive fix stay in place. The optional
applications share the current implementation. Packaging and verification
retain the repository's F-Droid source build and release history. No debug
application is a replacement release or an F-Droid submission.
