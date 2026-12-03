# Ventoid on Google Play

The Play build targets Android 16 (API 36). The standard build uses its existing Android SDK settings. Both builds use `com.ventoid.app` and the same application source.

## Build and verify

Install JDK 17, Android SDK Platform 36, and Android NDK 28.2.13676358. Build without release signing credentials, then rebuild the old USB native libraries for 16 KiB page sizes.

```sh
bash gradlew -PventoidPlay=true :app:lintRelease :app:testDebugUnitTest :app:bundleRelease
python3 scripts/rebuild-play-native.py app/build/outputs/bundle/release/app-release.aab \
  Ventoid-Play-unsigned.aab --toolchain /path/to/ndk/toolchains/llvm/prebuilt/host/bin
```

The script checks the source revisions, preserves JNI exports, and verifies ELF alignment for all four ABIs. The GitHub Actions workflow also verifies the bundle format, target SDK, and split APK alignment configuration. Sign the verified bundle with the existing Play Console upload key or a key designated during first-time enrollment. The Play app signing certificate controls cross-store update compatibility.

## Source and licenses

- [Ventoid application source](https://github.com/GPLaider/Ventoid/tree/play/ventoid-paid), GPL-3.0-only
- [libaums source](https://github.com/magnusja/libaums/tree/af89120aa434ccd97b985a6d66420c1b7e30a1ad), Apache-2.0
- [libusb source](https://github.com/libusb/libusb/tree/4239bc3a50014b8e6a5a2a59df1fff3b7469543b), LGPL-2.1-or-later. Its license ships in `app/src/main/assets/licenses/`.
- [Ventoy and boot asset provenance](../ASSET_PROVENANCE.md)

The build script identifies the pinned sources and linker parameters. To rebuild against your own compatible libusb source, update its pinned source and revision in the script, rebuild the unsigned bundle, and sign it with your own key for installation.
