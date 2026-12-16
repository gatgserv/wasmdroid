# WasmDroid 0.1.2 Play Console verification

Source `be935ce0d76173288d9aede8c9e12e0809d1a112`. The signed AAB uses
`ro.atgserv.wasmdroid`, version code 3, minimum API 28, target API 37 and the
existing Play upload certificate. Bundle validation and signature verification
passed. The bundle contains ARM64 and x86-64 native runtimes and declares
16 KiB page alignment. The signed payload matches the tested build output.

| Release | Uncompressed DEX | Obfuscation from R8 metadata |
| --- | ---: | ---: |
| 0.1.0 | 25,451,992 bytes | R8 metadata absent |
| 0.1.1 | 3,340,516 bytes | 85.83% |
| 0.1.2 | 3,346,256 bytes | 85.87% |

The percentages are the complement of R8's `noObfuscationPercentage`.
The 0.1.2 AAB contains its mapping. Signed bundle size is 67,162,875 bytes.
SHA-256 is `590f4abc6273ec7c8d652f5f2cf7c637e2ce7d7360757cdb0ac078f4ef08c862`.
Play Console analysis and physical runtime memory measurements are pending.

## Checks

```powershell
.\android\gradlew.bat -p android --offline :app:bundleRelease :app:lintRelease '-PwasmdroidAbis=arm64-v8a,x86_64' -PwasmdroidRuntime=true -PwasmdroidRustProfile=release -PwasmdroidCompiler=cranelift
bundletool validate --bundle=WasmDroid-0.1.2.aab
jarsigner -verify WasmDroid-0.1.2.aab
cargo fmt --all --check
cargo test --locked --offline -p wasmdroid-engine -p wasmdroid-ffi
cargo clippy --locked --offline -p wasmdroid-engine -p wasmdroid-ffi --all-targets -- -D warnings
```

Gradle, release lint, 298 host Rust tests, formatting and Clippy passed.
The device UI checks used debug-signed splits generated from the same optimized
release build. ADB and UI Automator targeted each selected device explicitly.

- Sony Xperia G8142 (ARM64, Android 15 / API 35, dark theme, three-button
  navigation): Store and Settings displayed within the system bars. Verified
  portrait and landscape, where the navigation bar moves to the right. Opened
  the real Blogbase service form, entered text and checked the visible action
  above the keyboard. Opened Quick Settings shortcut configuration.
- Android 17 / API 37 emulator (x86-64, light theme, gesture navigation):
  Store and Settings stayed outside the system bars. Verified the service
  creation form and button with the keyboard shown, the light-theme status bar
  icon contrast and the Quick Settings configuration screen.
- Android 9 / API 28 emulator (x86-64): Verified installation, launch, Store
  input with the keyboard visible, Settings and Quick Settings configuration.
  The AVD has no onscreen navigation bar. Guest execution and individual widget
  actions were outside this smoke check.

The temporary installs were removed and the Sony's existing development
installation was preserved.
