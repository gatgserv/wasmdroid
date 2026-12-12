# WasmDroid 1.0 development

The integration checkout starts from d916364 plus the 0.1.2 display fixes. Release milestones are local until verified. Historical device checks cover their stated revisions.

<!-- agent:root:start -->
### 1.0.0-rc1 local release candidate

- The delivery APK and unsigned bundle are built from a37788d for arm64-v8a and x86_64. Isolated physical acceptance and prebuilt APK validation are in 720f2aa. The normal rebuild matched the delivered APK entry by entry and had the same bundle hash.
- 315 engine and bridge tests plus nine Notes tests passed. Formatting and strict Clippy passed. Debug and release lint each reported zero errors and five warnings.
- API 36 x86_64 passed 321 tests. Sony G8142 Android 15 arm64-v8a passed 51 tests with a separate same-length app ID plus the offline SQLite phase. The long SQLite-specific ID exceeded the existing group socket path budget. The user's normal installation remains in place. Both test-only package pairs were removed.
- See [the report](docs/verification/2026-12-12-wasmdroid-1.0.md) and [remaining acceptance](docs/remaining-work.md). No remote candidate CI, production signing, merge or publication. MySQL and WordPress are outside the verified SQLite functionality.

Last update: 2026-12-12 22:28:19 UTC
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
