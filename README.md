# WasmDroid

Run WebAssembly apps and local web servers on Android. WasmDroid is a free,
open-source app from ATG Services SRL. It runs compatible packages directly on
your device and requires no WasmDroid account.

## Local 1.0 release candidate

This checkout contains **1.0.0-rc1**. The store listing and hosted policy may
refer to an earlier release. See the [verification report](docs/verification/2026-12-12-wasmdroid-1.0.md)
for tested builds and open acceptance checks.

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
- View CPU and memory history, check a web endpoint, set a timeout, or schedule
  a single start or stop. [Service tools](docs/design/service-tools.md) also
  cover duplication, checking for updates and switching back one package version.
- [Manage files and databases](docs/design/data-tools.md), edit text and SQLite
  values, export standalone projects and keep a daily local backup while charging.
- Keep files in named volumes and configure Internet and local network access
  for each app.

WasmDroid supports Android 9 (API 28) and later. Compatibility depends on the
package version and its runtime requirements.

## Get started

1. In **Store → Get started**, pick **Host a website**, **Run Python**,
   **SQLite database** or **PHP development**. Choose **Set up** and download
   the tested package if needed. You can also search the public registry.
2. Review the project and create it. A website can use a sample or a one-time
   copy of a folder. Each project starts stopped with its own data.
3. In **My apps**, tap **Start**. Open the local web page or terminal. To edit
   files, stop the app and open **Details → Manage data**. A website or PHP
   project keeps your edits in its private volume.
4. Save an external copy of important data. Local backups disappear on
   uninstall. Project exports are unencrypted and require the exact package
   on the receiving device. Package rollback leaves modified data in place.

For a two-service project, choose **Task board**. Download Python if prompted,
review the group, then start it in **My apps** and tap **Open**. The web
page talks to a private SQLite worker. Only the database has the data mount.
See [group starters](docs/design/group-starters.md) for the limits.

To run the optional [Private notes example](examples/catalog-seeds/notes-db/README.md),
import its pinned Wasm module in advanced mode, then open **Store → Private notes
→ Review setup**. Only the web service publishes a loopback port.

[Google Play](https://play.google.com/store/apps/details?id=ro.atgserv.wasmdroid)
· [Privacy policy](https://wasmdroid.atgserv.ro/privacy.html)
· [Support](https://atgserv.ro/contact/)

## Contributing

See [Contributing](CONTRIBUTING.md) and the [development guide](docs/development.md)
for build and test instructions. WasmDroid is licensed under
[Apache-2.0](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md)
for component licenses.
