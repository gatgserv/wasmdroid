# Registry WebC v2 and offline SQLite on Android

Tested revision `8664acfa0d1cf2573611f91b5cbd932c43a085a9`, based on
`origin/main` at `f61068b43ca9d0a5b83c9fc72412329715753ef1`.
The device was a physical Sony G8142 running Android 15, API 35, arm64-v8a.
The Gradle debug builds used the release-profile Cranelift runtime.
Tracking issue [#1](https://github.com/gatgserv/wasmdroid/issues/1).

## Package and device evidence

Both public distribution requests below resolved `wasmer.io/sqlite/sqlite@0.2.2`.
The measurements use the downloaded bytes. The registry identifies both as V2.

| Requested distribution | Header | Bytes | SHA-256 |
| --- | --- | ---: | --- |
| V3 | WebC 003 | 3,575,496 | `4226126639def5cfbd30479a5849f433c50a2b8e0ff12530347f05cc5c319891` |
| V2 | WebC 002 | 3,575,511 | `435044351ae60f7fd07ff97c1cac083f1e46d43bd9bc811b249bb376ee328725` |

The online phase used the production supervisor to pull into an empty store.
It matched the V2 header, size and digest above. The registry declared the two
commands `sqlite` and `sqlite3` and no dependencies. The install test passed
in 2.484 s. Its debug APK SHA-256 was
`eb8e99968c30dab02bdd90a36a59f9d6ea15eafa8ab1fc0e9812b17acb722671`.

The offline phase installed a same-ID APK over the test app with its data
retained. Android denied the INTERNET permission for this app UID, including
its workers. The test reopened the installed image through the production
supervisor and selected `sqlite3` and `network: none` for each worker.

| Worker | Database | SQL | stdout | Exit |
| --- | --- | --- | --- | ---: |
| 1 | `:memory:` | `SELECT 1;` | `1` | 0 |
| 2 | `/data/probe.db` | `CREATE TABLE probe(n); INSERT INTO probe VALUES(42);` | empty | 0 |
| 3 | Same named volume, new worker | `SELECT n FROM probe;` | `42` | 0 |

The offline test passed in 5.156 s. Its APK SHA-256 was
`c98b7e959716f9e76f1d0e616d5b43d562bd76d75413f039d1a21c341b5c3ab9`.
Each instrumentation run executed one test, skipped zero and returned ADB exit 0.
Device radios stayed enabled. The runner removed both acceptance APKs for the
current user after the successful offline phase.

An earlier pair on `99faaab` also passed. Reusing its offline installation
for the next online test exposed a repeatability defect on the Sony. Android
reported INTERNET granted after the upgrade, but DNS from that UID failed
while the ADB shell could connect to the registry. The final runner starts
each install phase with a fresh test-only app, which also forces a real download.

## Regression coverage

- The Windows engine and FFI suites passed **301 tests**, with formatting and
  Clippy passing. The ARM64 release-profile driver and FFI passed Clippy with
  warnings denied for workspace targets. The vendored WASIX crate emitted its
  existing warnings. The dependency manifest boundary check passed.
- On the same phone the standalone ARM64 Rust test binary passed all three
  `webc_execution::` and four `local_package::` tests. An existing unlabelled
  V3 root invoked a V2 dependency offline and printed the expected WASI output.
  Missing dependencies, truncation, V1, wrong distribution labels and incorrect
  atom hashes produced errors. The binary SHA-256 was
  `ec85e908c4099403dd300167d5f9229620ff3655ef6cd2d577001f597e7748ce`.
- The production host CLI pulled the V2 SQLite blob. Live search returned a WASI
  command for SQLite and identified the WCGI-only PHP starter as incompatible.
  The static server still resolved to its previously verified V3 digest.
- The ordinary app and instrumentation APKs assembled successfully. The phone's
  installed base APK matched SHA-256
  `bc5f25b700e61469474d6df7517aaa8609f66ca5eb1fdd65bf4ab46e13378878`.
  The bridge, live V3 registry/Python, Store presentation/search and diagnostic
  report suites passed **42/42**, with zero skips, in 46.662 s.
  Android lint reported zero errors and five warnings: three tool/dependency
  updates and two typography suggestions on existing strings.

## Reproduction

Use the Android SDK, NDK, JDK and rustup setup in the development guide.

```powershell
cargo fmt --all --check
cargo test --locked -p wasmdroid-engine -p wasmdroid-ffi
cargo clippy --locked -p wasmdroid-engine -p wasmdroid-ffi --all-targets -- -D warnings
cargo clippy --locked --release --target aarch64-linux-android -p wasmdroid-wasmer-local -p wasmdroid-ffi --features wasmdroid-ffi/wasmer --all-targets -- -D warnings
cargo test --locked --target aarch64-linux-android --release -p wasmdroid-wasmer-local --lib --no-run
.\tools\test-android.ps1 -Serial $env:WASMDROID_TEST_DEVICE -Abis arm64-v8a -RustProfile release -SqlitePhase install -TimeoutSeconds 300
.\tools\test-android.ps1 -Serial $env:WASMDROID_TEST_DEVICE -Abis arm64-v8a -RustProfile release -SqlitePhase offline -TimeoutSeconds 300
.\android\gradlew.bat -p android :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug -PwasmdroidAbis=arm64-v8a -PwasmdroidRuntime=true -PwasmdroidRustProfile=release
$classes = 'dev.wasmdroid.app.EngineBridgeTest,dev.wasmdroid.app.RegistryProbeTest,dev.wasmdroid.app.RegistrySearchPresentationTest,dev.wasmdroid.app.RegistrySearchStateTest,dev.wasmdroid.app.DiagnosticReportTest'
.\tools\test-android.ps1 -Serial $env:WASMDROID_TEST_DEVICE -Abis arm64-v8a -RustProfile release -SkipBuild -TestClass $classes -TimeoutSeconds 600
```

The selected device ran the Rust binary with `webc_execution:: --test-threads=1`
and `local_package:: --test-threads=1` in a private test directory with a writable
TMPDIR. The Rust sources matched the tested revision throughout.

The SQLite evidence covers CLI queries and persistence between workers on this
phone. WCGI execution, local V2 file import, graphs requiring both V2 and V3
filesystem mount semantics, and other Android ABIs were outside this acceptance.
Remote CI and Play release testing were outside this local run.
