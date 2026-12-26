# Vendored libusboid

Ventoid vendors libusboid from GPLaider at revision
[`273832e717576467fa910adf313d706e7d604907`](https://github.com/GPLaider/libusboid/tree/273832e717576467fa910adf313d706e7d604907).

## License

libusboid is licensed under `GPL-3.0-or-later`. Ventoid is licensed under
`GPL-3.0-only`.

## Vendored Source and Local Changes

- `libusboid-core/src` and `libusboid-android/src` match the upstream source at
  that revision with local changes limited to two vendored core files.
- `libusboid-core/src/main/kotlin/io/github/gplaider/libusboid/UsbPipe.kt` adds
  the opt-in `probeBeforeReset` field at the end of `ScsiBlockDeviceConfig`.
  It defaults to `false` and documents its default BOT alternate setting 0 and
  LUN 0 scope.
- `libusboid-core/src/main/kotlin/io/github/gplaider/libusboid/ScsiBlockDevice.kt`
  skips the proactive class reset in `init()` only when that opt-in is true
  with default alternate setting 0 on LUN 0. That path starts with the existing
  bounded TEST UNIT READY probe and validated READ CAPACITY flow. All other
  configurations keep strict reset-on-open behavior. Transport error recovery,
  retries, writes and fault handling keep their original strict behavior.
- The Android module `libusboid-android/src` remains unchanged from upstream.
  The Android module `compileSdk` is adjusted from 36 to 35 for this build.
- Strict Gradle dependency lockfiles are added.
- Ventoid app unit tests consume the upstream fake pipe.
- No separate native libraries are bundled. libusboid uses Android USB Host
  with SCSI BOT LUN 0. Ventoy still requires 512-byte logical sectors. No
  libusbcommunication native library or libaums dependency is included.

## Verifying the Source Trees

From the Ventoid repository root, check out the same upstream revision and
compare both module source trees:

```sh
git clone https://github.com/GPLaider/libusboid.git /tmp/libusboid-upstream
git -C /tmp/libusboid-upstream checkout 273832e717576467fa910adf313d706e7d604907
git diff --no-index -- /tmp/libusboid-upstream/libusboid-core/src vendor/libusboid/libusboid-core/src
git diff --no-index -- /tmp/libusboid-upstream/libusboid-android/src vendor/libusboid/libusboid-android/src
```

The core `git diff --no-index` command is expected to report changes in exactly
two files: `libusboid-core/src/main/kotlin/io/github/gplaider/libusboid/UsbPipe.kt`
and `libusboid-core/src/main/kotlin/io/github/gplaider/libusboid/ScsiBlockDevice.kt`.
The Android module diff command is expected to exit with status 0 because
`libusboid-android/src` is unchanged.
