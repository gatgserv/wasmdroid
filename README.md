# WasmDroid

Run WebAssembly apps and local web servers on Android. WasmDroid is a free,
open-source app from ATG Services SRL. It runs compatible packages directly on
your device and requires no WasmDroid account.

## What you can do

- Download WebC v2 and v3 packages from the public Wasmer Registry or import a
  self-contained WebC file from Android storage. The Store shows the runner for
  each command and the configurations tested on Android.
- Serve compatible WCGI applications on a private HTTP endpoint. The PHP starter
  supports GET requests and form submissions through the local gateway.
- Open the tested SQLite release in a terminal and select a named volume to
  create or reopen a database offline.
- Check a stopped app's installed files and repair missing or damaged registry
  packages using their saved digests.
- Run apps and command-line tools locally. Start and stop each service and
  inspect its output.
- Open supported web apps on the phone, or share them over Wi-Fi using an
  address or QR code.
- Monitor CPU and memory usage and set an optional stop timer.
- Keep files in named volumes and configure Internet and local network access
  for each app.

WasmDroid supports Android 9 (API 28) and later. Compatibility depends on the
package version and its runtime requirements.

## Get started

1. Open **Store**, search for a package and download a release.
2. Choose **Create service** and configure the command and any required settings.
3. Open **My apps** and tap **Start**. If a web address appears, open it on your
   phone or from another device on the same Wi-Fi network.

[Google Play](https://play.google.com/store/apps/details?id=ro.atgserv.wasmdroid)
· [Privacy policy](https://wasmdroid.atgserv.ro/privacy.html)
· [Support](https://atgserv.ro/contact/)

## Contributing

See [Contributing](CONTRIBUTING.md) and the [development guide](docs/development.md)
for build and test instructions. WasmDroid is licensed under
[Apache-2.0](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md)
for component licenses.
