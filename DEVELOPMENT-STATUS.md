# WasmDroid 1.0 development

The integration checkout starts from d916364 plus the 0.1.2 display fixes. Release milestones are local until verified. Historical device checks cover their stated revisions.

<!-- agent:root:start -->
### 1.0.0-rc1 release verification

- Source `7d3005e` passed 315 engine and FFI tests, nine Notes tests, formatting and strict Clippy. The dual ABI bundle build and release lint passed (zero errors, five warnings).
- The 51-case arm64 physical rerun passed under the isolated same-length package ID. An optimized x86_64 upgrade from 0.1.0 to the candidate retained the installation and Advanced mode preference using the same local APK signing key.
- The AAB uses the existing Play upload key and passed bundle, payload, signer and alignment checks. See [release verification](docs/verification/2026-12-16-release-candidate.md) and the [earlier integration report](docs/verification/2026-12-12-wasmdroid-1.0.md).
- Play delivery, physical signed upgrade, remaining real-device checks and the [hosted policy update](https://github.com/gatgserv/wasmdroid/issues/9) are pending.

Last update: 2026-12-16 12:29:29 UTC
<!-- agent:root:end -->

<!-- agent:resource_restart_backend:start -->
### Data tools and portability

- Added bounded UTF-8 editing, folder filtering, guarded rename, structured SQLite browsing and cell editing, portable standalone projects and opt-in daily charging backups. See [data tools](docs/design/data-tools.md).
- Windows checks on the integration working tree based on 99302bb passed all seven data_tools and six data_management regressions with locked offline dependencies. Tests exercise staged save, stale and busy refusal, rollback journals, edited row constraints, pinned package identity, backup and restore isolation.
- Six DataToolsTest cases and a real registry DataTransferAcceptanceTest are available for coordinated execution. Android picker, provider, charging and scheduled-delivery acceptance remain separate. Project archives require the installed package and omit private settings. Local scheduled copies are removed on uninstall.

Last update: 2026-12-12 21:44:19 UTC
<!-- agent:resource_restart_backend:end -->

<!-- agent:catalog_updates_backend:start -->
### Individual service management

- Added on-screen resource history, worker and optional loopback HTTP checks, reviewed duplication, one-time start or stop alarms, registry update checks and a native release switch with one retained rollback package. Schema 8 protects the previous installed digest while it belongs to a service.
- Selected Windows Rust checks passed 52 cases on the integration working tree based on 99302bb, including four release regressions. Six Android ServiceToolsTest definitions await coordinated execution. Permission delivery, visual checks and physical acceptance remain separate.
- Rollback changes the package only. The operator must back up mounted data before an update. A release switch turns off network grants and automation, allocates a fresh browser profile and returns phone ports to automatic assignment.

Last update: 2026-12-12 21:41:48 UTC
<!-- agent:catalog_updates_backend:end -->
