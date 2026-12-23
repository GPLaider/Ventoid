# Vendored libusboid

Ventoid vendors libusboid from GPLaider at revision
[`ca05f28ea5cdc48ee6e232d873a6a3f15985f175`](https://github.com/GPLaider/libusboid/tree/ca05f28ea5cdc48ee6e232d873a6a3f15985f175).

## License

libusboid is licensed under `GPL-3.0-or-later`. Ventoid is licensed under
`GPL-3.0-only`.

## Vendored Source and Local Changes

- `libusboid-core/src` and `libusboid-android/src`, including tests, are
  byte-identical to the upstream source at that revision.
- The Android module `compileSdk` is adjusted from 36 to 35 for this build.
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
git -C /tmp/libusboid-upstream checkout ca05f28ea5cdc48ee6e232d873a6a3f15985f175
git diff --no-index -- /tmp/libusboid-upstream/libusboid-core/src vendor/libusboid/libusboid-core/src
git diff --no-index -- /tmp/libusboid-upstream/libusboid-android/src vendor/libusboid/libusboid-android/src
```

Each `git diff --no-index` command exits with status 0 when the source trees
match.
