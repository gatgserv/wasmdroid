# First-party private notes database fixture

This is an actual small two-service application with a normal web page and a
separate private persistent key/value database. The [Android integration tests](../../../docs/verification/2026-12-12-wasmdroid-1.0.md)
exercised the pinned binary on x86_64 and a Sony G8142 arm64-v8a. This example is absent from the production catalog and makes no SQLite, SQL, general database
server, network firewall or redistribution approval claim. It does not use the
older registry SQLite V2 artifact or assume Python's sqlite extension exists.

## What is implemented

One dependency-free Rust binary has two explicit roles:

| Service | Invocation after raw import | Data/network scope |
| --- | --- | --- |
| `db` | `main db /data` | Only this service mounts writable scoped `data`; guest TCP9090 has no host publication |
| `web` | `main web` | Embedded first-party page, guest TCP8080 with automatic loopback host allocation; fixed group alias `db:9090` |

The page loads, edits, saves and exports a plain-text note. Saved data belongs to
the service dataset, rather than localStorage or cookies. The page uses only
same-origin HTTP and includes no CDN, tracking, remote asset or account. A failed
load/save is displayed as a failure; the current text remains available to copy.
Save reports the captured text's result even if editing continues during the
request. Explicit reload confirms replacement of unsaved text.

The private binary protocol supports bounded GET/PUT keys. It has no arbitrary
SQL, execution, URL, filesystem path, outbound destination or authentication
configuration. The web process chooses the private alias itself, not from an
HTTP parameter. Internet/outbound-LAN permissions remain off. Native group-private
communication is the existing separate capability.

Limits are explicit: ASCII keys1–32 bytes,64 keys,4,096 UTF-8 bytes per value,
65,536 total value bytes and a1MiB journal. The UI uses key `main`. Updating an
identical value is idempotent and consumes no additional journal bytes. A full
journal refuses further changes; this demonstration implements no compaction,
eviction, deletion, automatic data reset or indefinite storage guarantee.

## Persistence and recovery boundary

Each PUT appends a monotonic sequence, bounded key/value and CRC32-framed record,
then calls `File.sync_all` before acknowledging success. CRC32 detects accidental
damage; it is not authentication, encryption or an adversarial integrity proof.
A write/sync failure poisons the current database handle, so it cannot pretend
that in-memory state is durable. The caller receives no successful save receipt;
a complete write may still be discovered after restart, making an identical
retry appropriate.

Restart replays complete valid records and truncates only a recognizable
incomplete final record. Corrupt complete records, unrelated existing short
files, unknown tails, invalid UTF-8 and out-of-bounds metadata fail without
discarding the existing file. This is a single-writer private-volume example;
there is no portable interprocess file lock or shared-writer support. Do not mount
the same database volume into another writer. Native scoped volume/mount authority
is supplied by WasmDroid, not by this example's `std::fs` calls.

Successful host fsync/restart checks do not establish Android virtual-filesystem
sync semantics, directory-entry durability, sudden power-loss durability or
storage-device guarantees. Initial journal creation has no separate portable
directory fsync claim. These limits must remain visible in eventual acceptance.

## Actual controlled build

The pinned [official WASIX Rust release](https://github.com/wasix-org/rust/releases/tag/v2026-09-18.1%2Brust-1.97)
contains the Windows compiler and `wasm32-wasmer-wasi` standard library. Its exact
URL,360,007,259-byte length and SHA-256 are in `toolchain.lock.json`. The public
[release metadata](https://api.github.com/repos/wasix-org/rust/releases/tags/v2026-09-18.1%2Brust-1.97)
was inspected, the archive was downloaded under a matching byte cap/time limit,
and its actual hash was verified before extraction. No global rustup link,
toolchain replacement, remote installer execution or production build was used.

`build.ps1` accepts that already downloaded archive, verifies the exact length
and hash again, inspects archive member paths and extracts into a **new** dedicated
directory under repository `.local`. It invokes the archive's compiler directly,
offline, without Cargo registry resolution. Source/toolchain paths are remapped.
It emits the raw Wasm, exact imported-digest Compose and a receipt containing
compiler facts, toolchain pin and source hashes. It does not run the Wasm.

From the repository root on PowerShell7:

```powershell
# Obtain the exact public URL/size/hash in toolchain.lock.json with a bounded
# downloader. A partial or mismatched archive is rejected by the build.
.\examples\catalog-seeds\notes-db\build.ps1 `
  -ToolchainArchive .local\notes-db-toolchain\wasix-rust-v2026-09-18.1-windows.tar.gz `
  -OutputDirectory .local\notes-db-wasix-build-fresh
```

The official [WASIX Rust guide](https://www.wasix.org/docs/language-guide/rust/installation/)
also documents `cargo wasix`; its on-demand installation is unnecessary for this
fixture's pinned direct-compiler path. This fixture has no external Rust crates.
That fact does not remove compiler/standard-library code or its notice review.
First-party source is Apache-2.0 under the repository license. The release tag
resolves to source commit `706d63224a7ce7be61ceb9d0525fe942d99a93df`.
Its [COPYRIGHT](https://github.com/wasix-org/rust/blob/706d63224a7ce7be61ceb9d0525fe942d99a93df/COPYRIGHT)
records Rust's Apache-2.0 OR MIT licensing and separate component notice inventory.
The inspected binary archive contains `bin`/`lib` but no `COPYRIGHT-library.html`
or license files. Obtain or generate the matching standard-library component
notice bundle and review the exact included code before distribution. The source
tag and archive pin are concrete provenance facts, not a verified rebuild of the
toolchain itself or a legal verdict for every component.
The compiler identifies itself as `rustc1.97.1-dev`, LLVM22.1.6, host
`x86_64-pc-windows-msvc`; it reports its source commit as unknown. Do not replace
that actual fact with an invented compiler attestation.

Two fresh independent archive extractions/build directories produced byte-identical
Wasm. The current actual build is166,220 bytes,
`sha256:7afb85df182a15bae892c375ae23f642e425e5b818d677513964a27a05a7bb5a`.
`artifact.draft.json` records it as **raw Wasm**, never a fabricated public WebC.
Rebuilding different source changes this pin. Use the build receipt and generated
Compose rather than changing a hash string to make unrelated bytes appear valid.

## Executable host checks

```powershell
& "$env:USERPROFILE\.cargo\bin\cargo.exe" test --locked `
  --manifest-path examples/catalog-seeds/notes-db/Cargo.toml `
  --target-dir .local/notes-db-host-target
```

Nine focused host tests passed on Windows (latest test execution2.05s): actual
TCP page→private service save/read, real database/listener restart, preservation
of another dataset, every interrupted-tail cut, complete corruption and unrelated
file preservation, Unicode/empty/missing values, exact capacity/idempotent retries,
malformed/cross-origin mutation rejection and truthful unavailable response.
These execute native host code, not the WASIX binary, Android adapters or WebView.

## Prepared import and physical acceptance contract

1. Import the actual `.wasm` through the normal bounded local-package preview and
   commit flow. Inspect the actual `main` command, raw kind and digest. Do not
   substitute public registry provenance or relabel it WebC. Import starts no app.
2. Review `compose.imported.json` against the actual generated build receipt.
   Create exactly two uniquely test-owned groups through normal installed-only
   Compose preview/create. Each gets a separate scoped data volume; web depends
   on db, db has no host port, web alone publishes guest8080. No external volume,
   Internet or outbound-LAN grant is required. Creation starts no guest.
3. Start both groups through the current common owner. Require real readiness and
   actual current-generation web endpoints; receive the first-party page. HTTP
   GET `/v1/notes/main` must be404 before first save, never a fabricated empty200
   when db is unavailable. PUT uses the exact headers produced by the page.
4. Save distinct neutral test strings through each web endpoint and read them
   back. Stop/retry/restart one group's db through supported owner controls and
   require the same dataset value after actual new worker readiness. Preserve
   the other group's generation/content; stopping db must make the first web's
   API fail503 until db is ready again. Do not assume dependency means readiness.
5. Open the actual page in the embedded provider and exercise save/reload/export,
   Unicode, byte limit, background/rotation and storage-error wording. This is
   separate from HTTP client checks and browser-origin/profile acceptance.
6. Observe actual terminal/Stop receipts and worker/socket cleanup. Clean only
   the two captured native target lineages with latest version/state fencing.
   Remove only their original captured datasets after confirmed group removal;
   preserve/report if authority cannot be revalidated. Never delete shared
   imported packages/cache or unrelated apps as a cleanup shortcut.

Prerequisites are the matching current source/APK/native compiler, selected
physical arm64 phone/provider, actual import and current owner authority.
Record exact artifact/source/seed-free dataset facts, commands, ABI/OS/provider,
HTTP/private-flow/restart/persistence/cleanup results and unexecuted checks.
On the dedicated API 36 emulator, the reviewed raw import, two groups,
HTTP read/write and restart isolation have passed. In the app, import
the pinned Wasm under **Store** with advanced mode enabled, then choose
**Private notes → Review setup → Create group**. The first-party setup
marks the web endpoint for **My apps → Open**. Importing the generic
Compose file alone does not set these presentation labels. The physical
arm64 test used the isolated app and the test APK as its byte source. A real
document picker and embedded Notes page interaction remain separate.

## Remaining production-catalog boundary

Installed local-digest Compose is supported by the product. Signed curated stack
artifacts currently require immutable public registry references; this source
fixture does not extend that contract. A reviewed reproducible WebC packaging
step, owner-approved public package identity/hosting, exact digest/commands,
notices and actual Android evidence are still needed before a normal curated
entry can be signed. Genuine icon/screenshots/credits and the current reviewed
curated install/seed publication flow remain separate. No placeholder registry
version, URL, license verdict, attestation or `android_verified:true` is invented.
