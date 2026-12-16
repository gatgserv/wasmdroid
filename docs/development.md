# Development guide

## Layout

| Path | Purpose |
| --- | --- |
| `engine/` | Serializable API, catalog validation, storage, driver contract |
| `engine/drivers/wasmer-local/` | Wasmer-only dependencies and finite WASI probe |
| `engine/ffi/` | UniFFI Android boundary |
| `android/` | Native Compose Android app and acceptance harnesses |
| `catalog/` | Historical catalog schema and fixtures |
| `docs/` | Contracts, backlog and verification evidence |

## Rust checks

Use Rust **1.95.0 through rustup**, not a separate Rust MSI installation.
Dependencies are committed in `Cargo.lock`. Wasmer 7.4.2 / WASIX 0.704.2 are pinned
because Wasmer 7.5 requires Rust 1.96. Wasmer imports must stay inside its driver crate.

```sh
cargo test --locked -p wasmdroid-engine -p wasmdroid-ffi
cargo fmt --all --check
cargo clippy --locked -p wasmdroid-engine -p wasmdroid-ffi --all-targets -- -D warnings
```

On Linux, the runtime probe can also be checked directly:

```sh
cargo test --locked -p wasmdroid-wasmer-local
cargo run --locked -p wasmdroid-wasmer-local --example probe
```

The selected Cranelift backend does not support native Windows. Run its probe
on Android, or Linux; the runtime-neutral engine checks also run on Windows.

## Android development on Windows

For the 1.0.0-rc1 dual ABI build, pinned optional Notes fixture and the three
regression groups, see [the integration commands](verification/2026-12-12-wasmdroid-1.0.md).
Use an isolated test install for live registry, service, UI and backup tests.
For service groups on a dedicated test install, build both APKs with
`-PwasmdroidDeviceAcceptance=true` and use `-SkipBuild -IsolatedSuite device`
in `tools/test-android.ps1`. The app uses `ro.atgserv.wasmtests` with the same
socket path budget as the regular application. Reserve the longer
`.sqliteacceptance` package ID for SQLite-specific tests. The runner checks
package names, target and permission mode with Build Tools 36.0.0 before
installing prebuilt APKs. Isolated suites leave the test packages installed
for follow-up runs. Use only a test-owned fixture and remove only the packages
created by that run. See the integration record for exact commands.

Install JDK 21, Android SDK platform 37 (`platforms;android-37.0`), SDK Build
Tools 36.0.0, NDK **28.2.13676358**, and rustup. The app supports Android 9
(API 28) and higher.
Set `ANDROID_HOME` (or use the standard `%LOCALAPPDATA%\Android\Sdk` location).
Gradle invokes `tools/build-native.ps1`, which cross-compiles the engine and
generates matching Kotlin bindings. No manually copied bindings are committed.

```powershell
$env:JAVA_HOME = 'C:\path\to\jdk-21'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
cd android
# arm64 phone, includes the actual runtime probe:
.\gradlew.bat :app:assembleDebug -PwasmdroidRuntime=true
# x86_64 emulator:
.\gradlew.bat :app:assembleDebug -PwasmdroidAbis=x86_64 -PwasmdroidRuntime=true
```

The default bridge-only build omits Wasmer. The app explicitly shows that the
execution probe is unavailable. To include both architectures use
`'-PwasmdroidAbis=arm64-v8a,x86_64'` (quote the argument in PowerShell). Native libraries currently use the Rust debug
profile: their size and speed are not release performance measurements.

Target a specific existing emulator/device for the focused integration tests from
the repository root (set `JAVA_HOME`/`ANDROID_HOME` as above):

```powershell
.\tools\test-android.ps1 -Serial emulator-5586 -Abis x86_64
```

These tests check the packaged native bridge and built-in `fd_write` module.
The runner uses `adb -s` throughout, has a bounded instrumentation timeout,
and stores its output under `.local/test-results`. It installs/replaces only
WasmDroid and its test APK; it preserves app data and does not reset devices.
They do not satisfy the registry/Python/HTTP Stage 0 acceptance criterion.
The Windows build script is the first supported Android build host; a portable
Linux/macOS packaging script remains backlog work.

The live registry/Python suite is separate and explicitly selected. A connected
arm64 phone uses `-Abis arm64-v8a`; an emulator uses `x86_64`:

```powershell
.\tools\test-android.ps1 -Serial <device-serial> -Abis arm64-v8a -RustProfile release -TestClass dev.wasmdroid.app.RegistryProbeTest -TimeoutSeconds 600
```

To test WebC v2 and offline startup, run both phases on the same Android device.
The first installs the exact registry release of SQLite into a separate debug app.
The second replaces that APK with one that lacks the Android Internet permission,
retains its package store, and launches `sqlite3` through the service supervisor.
The install phase checks the container header and pinned digest, damages a
test-owned blob and repairs the exact release. The offline phase checks SQL
output and reopens a database in an interactive terminal on the same volume.
The installer starts with a fresh `ro.atgserv.wasmdroid.sqliteacceptance` test
package for the current Android user. The offline phase removes that fixture
and its instrumentation APK after a successful run.

```powershell
.\tools\test-android.ps1 -Serial <device-serial> -Abis arm64-v8a -RustProfile release -SqlitePhase install -TimeoutSeconds 300
.\tools\test-android.ps1 -Serial <device-serial> -Abis arm64-v8a -RustProfile release -SqlitePhase offline -TimeoutSeconds 300
```

To exercise local import on API 29 or later, supply the original V2 WebC from
the same release. The runner checks its SHA-256, creates a fresh test app
without the Internet permission, imports a Downloads document through the
supervisor and runs an SQL query.

```powershell
.\tools\test-android.ps1 -Serial <device-serial> -Abis arm64-v8a -RustProfile release -SqlitePhase local -SqliteWebc <path-to-sqlite.webc> -TimeoutSeconds 300
```

The public PHP acceptance test downloads the pinned starter, serves the bundled
page, then checks GET and POST with a test script on a read-only named volume.

```powershell
.\tools\test-android.ps1 -Serial <device-serial> -Abis arm64-v8a -RustProfile release -TestClass dev.wasmdroid.app.WcgiPhpAcceptanceTest -TimeoutSeconds 300
```

`-RustProfile release` includes optimized Rust inside a debug-signed Android APK.
For packaging directly through Gradle, use `-PwasmdroidRustProfile=release`.
Keep Android debug/release signing separate from the Rust compilation profile
when reporting measurements. The default hermetic suite selects only `EngineBridgeTest`.

For a host-side registry check without a native Windows Wasmer backend:

```sh
cargo run --locked -p wasmdroid-engine --example registry -- search python
cargo run --locked -p wasmdroid-engine --example registry -- pull wasmer.io/python/python .local/registry-spike
```

Product screens are specified in [UI design](design/ui-flow.md)
and sketched before their Compose implementation.

The separate live HTTP suite also checks concurrent guest-port/document-root isolation:

```powershell
.\tools\test-android.ps1 -Serial <device-serial> -Abis arm64-v8a -RustProfile release -TestClass dev.wasmdroid.app.HttpProbeTest -TimeoutSeconds 600
```

The historical loopback probe requires registry HTTPS and uses `127.0.0.1`.
Stop reports whether SIGKILL escalation was needed and verifies execution work
has unwound, independently of the WASIX process status. See the
[HTTP verification report](verification/2026-11-16-loopback-http.md).

The historical combined interruption suite reported failures. See the
[storage and cancellation checkpoint](verification/2026-11-16-lifecycle-storage.md)
and [common-supervisor service design](design/service-supervision.md).

Explicit development measurements are documented in
[the runtime report](verification/2026-11-16-runtime-measurements.md).
`-Compiler singlepass` selects a non-production experiment; its Android release
variant is disabled. Cranelift remains the default. Warm benchmark relaunches use
a same-process memory cache, not persistent compiled files.
