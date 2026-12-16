# Remaining implementation and acceptance

The 2026-11-18 owner decisions define the Android v1 internal APK. Store uses
public Wasmer Registry packages. Resource controls show observed service-process
RAM/CPU and allow an optional execution timeout. A blank timeout applies no
WasmDroid execution deadline. Embedded browser sessions use separate WebView
profiles per application. Hard RAM/CPU caps and complete WebView traffic control
are deferred.

## Release checks for 1.0.0-rc1

The [December report](verification/2026-12-12-wasmdroid-1.0.md) records the current
local build. The release queue below separates emulated coverage from real
phone, provider and publication decisions.

| Priority | Acceptance on the exact candidate |
| --- | --- |
| 1 | On a dedicated arm64-v8a device, verify an upgrade under the normal package ID from a build with the same signing key and existing test data. Verify all Store starters, offline reopening, PHP edits, SQL persistence, group Open, private service restart and isolated WebView profiles. |
| 2 | Exercise the actual folder picker, external ZIP export/import, full storage, restore, an interrupted copy, app rotation, large text, display insets and accessibility. Confirm saved revisions and separate volumes. |
| 3 | Verify schedule access denied, granted, cancelled, late and reboot cases, a real charging job and last-good recovery, foreground notification and Stop all. Observe resource history and opt-in web checks across a restart. |
| 4 | Repeat the physical Wi-Fi, guest DNS and timed TCP checks with the controlled peer. Run CI on the proposed revision after authorized submission. |
| 5 | Review packaging, notices, the public privacy page and release signing. Publication and merging require separate owner authorization. |

The Task board uses a real SQLite database inside a private Python worker.
The fixed operations API is specific to this application. The
[WordPress investigation](verification/2026-11-18-wordpress-setup-and-local-mariadb.md)
still needs a compatible MySQL server and separate end-to-end acceptance.

Lifecycle, standalone restart/boot, native configuration, stack import/edit,
local package import, volumes/mounts/SAF, live logs/TTY, compiled cache, browser
profile retention/erase, widgets/tile, notification summary, selected Wi-Fi
ingress/QR, and reviewed diagnostic reports have local implementations. Their
device, provider and visual acceptance remain tracked in the
[implementation status](implementation-status.md). LAN/report checkpoints are
recorded in [their verification report](verification/2026-11-17-lan-worker-reports.md).

## Deferred and separately tracked work

The earlier estimates for a WasmDroid curated catalog included selecting and
packaging apps, per-recipe verification, media, hosting and trust. Those
activities are outside the v1 Store scope. Stack acceptance may use suitable
existing public artifacts or internal test fixtures. A database candidate and
a shipped catalog entry are separate from verifying the ordinary Store path.

Hard RAM/CPU limits and complete WebView traffic control are deferred. Process
measurement, execution timeouts and WebView profile separation each have their
own acceptance criteria. Explicit changes to previously saved WebView origins
and persistent CAS quota policy remain separate from those criteria.

Guest Internet/LAN access uses separate default-off permissions, including
same-Network DNS with either grant. Standalone startup, running handover and
managed-group grants have local source implementations. Actual network
behavior remains subject to physical acceptance.

One selected phone sequences installation and device checks. Source fixes,
independent checks and documentation can proceed in parallel. Final timing
depends on check results and repairs. Submit for remote CI and evaluate
distribution separately following the authorized workflow.
