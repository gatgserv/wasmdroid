# Android package workflows and WCGI

Device: physical Sony G8142, Android 15 (API 35), arm64-v8a. The debug
application and its instrumented tests use the Gradle-built Cranelift runtime
in the Rust release profile. Implementation revision:
`b74d0e919504c9451d1a76a46db5af5ecd4b5c8d`.

## What ran on the phone

| Workflow | Artifact or configuration | Acceptance assertion |
| --- | --- | --- |
| Registry install and explicit repair | `wasmer.io/sqlite/sqlite@0.2.2`, WebC 002, 3,575,511 bytes | A fresh install matched the pinned SHA-256. After changing a byte in the isolated cache, verification reported corruption. Repair restored the exact bytes and the app stayed stopped. |
| Offline SQLite terminal | `sqlite3 /data/app.db`, writable named volume, TTY, open stdin, network disabled | Created a table and inserted 4711, quit the CLI, reopened the saved app with the same volume, then read 9422 with `SELECT n * 2 FROM entries`. |
| Offline SQL across workers | The same package with `network: none` | One worker returned 1 in memory. A separate pair committed and read 42 from the same database file. |
| Local WebC import | Fresh app UID without Android Internet permission and empty image store | Previewed a Downloads document, committed its digest-based local identity and obtained 5 from `SELECT 2 + 3`. |
| WCGI via Store configuration | `wasmer.io/wasmer-examples/php-wcgi-starter@0.2.3`, command `php`, WebC 002, one loopback port | The package served its bundled PHP page with HTTP 200. With a read-only script volume, GET returned `GET\|one\|`. Form POST returned HTTP 201, `X-WasmDroid: php` and `POST\|two\|offline PHP`. |

SQLite SHA-256 was `435044351ae60f7fd07ff97c1cac083f1e46d43bd9bc811b249bb376ee328725`.
PHP SHA-256 was `40f3307aaea37adf56bc6eaf1d77bb212f4b5fcf094f19c0a9ad4505fd959b25`.
The offline instrumentation checked that Android denied `INTERNET` to the test
app UID. Device radios remained available to other apps. The document test
used the Android Downloads content provider and the app's normal import
supervisor. It did not automate the system file picker.

## Reproduction

Run the following from the repository root, substituting the selected device
serial and the exact SQLite V2 container.

```powershell
$deviceOptions = @{ Serial = '<device-serial>'; Abis = 'arm64-v8a'; RustProfile = 'release'; TimeoutSeconds = 540 }
.\tools\test-android.ps1 @deviceOptions -SqlitePhase install
.\tools\test-android.ps1 @deviceOptions -SqlitePhase offline
.\tools\test-android.ps1 @deviceOptions -SqlitePhase local -SqliteWebc '<sqlite-v2.webc>'
.\tools\test-android.ps1 @deviceOptions -TestClass dev.wasmdroid.app.WcgiPhpAcceptanceTest
```

The install and local tests each start with fresh test-owned app data. Run the
offline phase immediately after the install phase to reuse the downloaded
package. The temporary SQLite application has its own Android package ID.
All three instrumented phases passed, one test each. Elapsed test times were
4.144 seconds (install and repair), 8.133 seconds (offline) and 4.069 seconds
(local import).

## Regression checks

- Host `cargo test -p wasmdroid-engine --tests` passed 297 tests.
  `cargo test --locked -p wasmdroid-ffi` passed 7 tests.
  `cargo fmt --all -- --check` and
  `cargo clippy --locked -p wasmdroid-engine -p wasmdroid-ffi --all-targets -- -D warnings` passed.
- Gradle `:app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug`
  passed with `-PwasmdroidAbis=arm64-v8a -PwasmdroidRuntime=true -PwasmdroidRustProfile=release`.
  Lint reported zero errors and five warnings for dependency updates and
  existing punctuation. The standard debug APK SHA-256 was
  `e5913b05c1f4a19ec042a35393bf77449d7d73d0a38557c8a7260769ef9ea90d`.
  The installed standard APK on the phone matched that hash after the tests.
- The device instrumentation selection included `EngineBridgeTest`,
  `RegistryProbeTest`, `RegistrySearchPresentationTest`, `RegistrySearchStateTest`,
  `LocalPackagePresentationTest`, `LocalPackageImportTest`, `LocalPackageOwnerTest`,
  `ServiceConfigurationDraftTest`, `ServiceConfigurationControllerTest`,
  `ServiceConfigurationTest`, `SupervisedHttpAcceptanceTest` and `WcgiPhpAcceptanceTest`.
  All 69 tests passed on the selected phone in 80.659 seconds.
- Build the native driver tests with
  `cargo test --release --locked -p wasmdroid-wasmer-local --target aarch64-linux-android --lib --no-run`.
  On the selected phone, run the resulting binary under the debug app UID
  with `TMPDIR=.` and `--test-threads=1`. The private Unix socket regression
  needs a short test directory in an app context that permits its socket IO.
  The native tests cover atom-only V2 packages, a V3 root with a V2 dependency,
  bounded WCGI requests and responses, a real 30-second deadline (HTTP 504)
  and stopping an active guest.
  All 98 tests passed in 33.00 seconds, with zero ignored. The final native
  test executable SHA-256 was
  `44536a14e1b4000462a4dbdc4c751067aaebf38f6a460ff253084686422af07c`.

An early native run exposed an implicit mount of a nonexistent legacy
`atom` volume. The runtime now checks the V2 volume index before synthesizing
that mount. The original atoms-only test passes without adding a dummy volume.
A shell-UID Unix socket run initially failed, then passed in the app context.
The final build also resolves an intermediate resource-generation failure
while the offline action's string resources were being edited.

## Scope

The Store matches evidence by package release, blob digest, command and
process ABI. The label lists the tested configuration. These results cover
arm64-v8a on Android 15. There was no run on x86_64, another Android version,
or against an external LAN client. The WCGI HTTP verifier used actual guest
execution through the private port published by the supervisor.
