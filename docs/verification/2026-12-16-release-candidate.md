# WasmDroid 1.0.0-rc1 release verification

16 December 2026. Tested source `7d3005e9aafde9dbde181358d71c32f8716c03ba`.
The signed candidate uses `ro.atgserv.wasmdroid`, version code 5, min SDK 28 and
target SDK 37. The December 12–13 campaign remains in the
[original integration record](2026-12-12-wasmdroid-1.0.md).

## Host and Android checks

Windows with Rust 1.95.0 via rustup, JDK 21, Android SDK 37 and NDK 28.2.13676358.
The Notes test assets were staged as described in the original integration record.

```powershell
cargo fmt --all --check
cargo test --locked --offline -p wasmdroid-engine -p wasmdroid-ffi
cargo clippy --locked --offline -p wasmdroid-engine -p wasmdroid-ffi --all-targets -- -D warnings
cargo test --locked --offline --manifest-path examples/catalog-seeds/notes-db/Cargo.toml --target-dir .local/notes-target
./android/gradlew.bat -p android --no-parallel --max-workers=2 --offline --console=plain :app:bundleRelease :app:lintRelease :app:assembleDebug :app:assembleDebugAndroidTest '-PwasmdroidAbis=arm64-v8a,x86_64' -PwasmdroidRuntime=true -PwasmdroidRustProfile=release -PwasmdroidNotesDatabase=true -PwasmdroidDeviceAcceptance=true
```

Formatting and strict Clippy passed. Engine and FFI passed 315/315, with zero
ignored. The Notes fixture passed 9/9. Gradle completed in 32 seconds with
cached release outputs. Release lint reported zero errors and five warnings.
The unsigned bundle hash matched the previous build.

The 51-case physical service suite from the integration record passed 51/51
in 129.415 seconds on the Sony G8142, API 35, arm64-v8a. It covered the four
registry starters, HTTP isolation, PHP requests, private database groups,
backups and SQLite persistence, project transfer, package rollback, and import.
The package pair was built with release-profile Cranelift and installed under
the separate `ro.atgserv.wasmtests` debug ID using the same class selection as
[the original physical run](2026-12-12-wasmdroid-1.0.md#full-physical-service-suite).

```powershell
pwsh -NoProfile -File tools/test-android.ps1 -Serial <selected-phone> -Abis arm64-v8a -RustProfile release -RuntimeEnabled true -TimeoutSeconds 590 -SkipBuild -IsolatedSuite device -TestClass $classes
```

The new app and test APK hashes matched the original physical run. The two
owned test packages were removed and the regular installation was preserved.
The offline, controlled LAN, and full physical visual suites were outside this rerun.

## Release artifact and local upgrade

| Artifact | Bytes | SHA-256 |
| --- | ---: | --- |
| Unsigned AAB | 68,690,641 | `114d18caccd75ddc556f9a4d4a897e803a7b199b2a37b05ffc35b9410c6f1310` |
| AAB signed with the existing Play upload key | 68,702,730 | `108708859673de6757a2fc7f1fec965e5479f14df72bb0f2926e01a5df71b7c1` |

`jarsigner -verify` and `bundletool 1.18.3 validate` passed. The signer matched
0.1.2 and all 116 non-signature payload entries matched the unsigned AAB.
`bundletool dump manifest` verified package and version metadata.
`bundletool dump config` reported `PAGE_ALIGNMENT_16K`. NDK `llvm-readelf -lW`
verified 16 KiB alignment for all load segments across six native libraries.

On an isolated API 36 x86_64 emulator with 4 KiB pages, optimized universal APKs
from the 0.1.0 and 1.0.0-rc1 bundles used the same local test key. Both passed
`apksigner verify` and `zipalign -c -P 16 4`. After setting Advanced mode in
0.1.0, `adb -s <selected-emulator> install -r` installed version code 5 under
the normal shipping ID. Launch and Settings succeeded, the first install time
was preserved, and Advanced mode remained on. No WasmDroid crash was observed.
The supervisor held the shared emulator reservation and stopped the owned AVD.
Coverage here is the optimized local APK upgrade and one settings preference.
The Play-delivered, Play-signed arm64 upgrade with existing service and volume
data remains pending.

## Distribution checks

The public [Google Play listing](https://play.google.com/store/apps/details?id=ro.atgserv.wasmdroid)
was reachable. The [public privacy policy](https://wasmdroid.atgserv.ro/privacy.html)
returned HTTP 200 and matched four of the six candidate paragraphs after
normalizing HTML whitespace. It omits the candidate disclosures for package
update checks, unencrypted project archives, scheduled backups, service
schedules and local web health checks. See [issue #9](https://github.com/gatgserv/wasmdroid/issues/9).

The release queue retains the [remaining acceptance](../remaining-work.md).
Play submission, Play delivery and certification require their own evidence.
The local hardware results are separate from CI on the review branch.
