# Files, SQLite and portable projects

These tools extend the existing [named-volume transfer contract](data-management.md).
The common supervisor still owns service lifecycle. New file operations require
a stopped app, an up-to-date record with the selected volume mounted and a
native exclusive lease. Stop all apps sharing that volume before editing.

## Files and SQLite

Open **My apps → Details → Manage data**. Search within the current folder, create text
files or folders and rename entries. Import, export, backup and restore remain
available. Rename checks the selected entry size and modification time and
refuses replacement. File edits use a SHA-256 comparison on the current bytes
under the same exclusive lease as the staged atomic replacement. A stale
editor cannot silently replace a new version. Text is UTF-8, excluding NUL,
up to 128 KiB. Drafts are private ViewModel state and can be lost when Android
terminates the process.

**Browse SQLite** appears on files ending in .db, .db3, .sqlite and .sqlite3.
It supports individual SQLite files up to 16 MiB in rollback journal mode.
Close the database first. WAL format, sidecar files and unsupported schemas
are refused. The browser lists ordinary rowid tables, up to 128 tables, 32
visible columns and 16 rows per page. Press a value to edit it. The editor
uses SQLite column affinity when saving text. NULLs, binary cells, large text
and databases with triggers are read-only. This viewer does not expose a SQL
console or edit the database schema.

Native code works on a bounded private scratch copy, with an instruction
budget, trusted schema disabled, triggers disabled, no attached databases
and foreign keys enforced. It verifies selected identifiers against the
schema and binds values. An edit must affect exactly one row. Conflicting
updates abort, including constraints with a default replacement policy.
Only after a successful quick check and page read is the file published
through the staged data importer. Keep a separate backup before editing.

## Portable project

1. Stop a standalone service. In **Manage data**, select **Export project**.
2. Review the release, command, mounts and optional custom arguments. The
   resulting ZIP is unencrypted. Files, names and arguments may contain
   private information. Choose a trusted destination.
3. On the other device install the exact package including its digest.
4. Choose **Settings → Import project** and review the manifest. Import only
   projects you trust. Review the new stopped copy before starting it.

Each ZIP begins with `wasmdroid-project.json` (format `wasmdroid.project`,
version 1, up to 128 KiB) and contains one `slot-N.tar.gz` per distinct named
volume, in first-mount order. Each data set is captured independently.
Stop other writers for the duration of a multi-volume export. The archive
uses the existing bounded native backup and restore routines. Project transfer
caps the sum of compressed volume streams at 1 GiB and additionally limits
each extraction by remaining budget and writable storage. Archive entry names
never choose destination paths. The review rechecks the header on reopening.
Validation and CRC checks cannot establish publisher identity or authenticate
an archive.

The importer builds a fresh local specification and allocates new volumes.
It revalidates the installed digest in the creation transaction. External
network grants, automatic startup policies, original host ports, custom
environment settings, private labels, browser storage and executable packages
are excluded. The known PHP document-root settings and exact default
arguments of the shipped starters are retained. User-defined arguments
require explicit inclusion on export. Check advanced configuration and
restore any needed private settings manually. Group templates remain a
separate workflow. A failed transfer can leave an incomplete external
document. Failed imports attempt to reclaim only newly created volumes.
An interrupted import may leave unattached data sets for manual review.

## Daily backups

Enable **Daily backup** on a selected data set in **Manage data**. The app
requests a periodic Android job every 24 hours while charging and with
sufficient storage. Delivery is best effort. A busy data set is skipped
without stopping services. The job binds to the common owner without
requesting service recovery. It checks volume name and creation timestamp.
Snapshot writers run sequentially through archive publication and cleanup.
Each queued writer rechecks the saved plan before opening the volume.
The last complete local copy remains available if a subsequent snapshot
fails. Copies are limited to 1 GiB compressed each, subject to free space,
with a 16 MiB transfer reserve.

**Settings → Scheduled backups** lists each plan and the last completed
snapshot. **Save a copy** exports the standard portable volume archive for
use with **Restore backup**. Disabling a plan keeps the last snapshot.
**Remove backup** explicitly removes the plan and its local copy. Removing
an app or reconnecting a new volume does not move the old schedule. Local
copies are stored in private no-backup storage and disappear on uninstall.
Save separate copies outside the app for disaster recovery.

## Regression entry points

- `cargo test --locked --offline -p wasmdroid-engine --test data_tools --test data_management`
- Android `DataToolsTest` covers project redaction and portable settings,
  archive review, exact package matching, file naming and schedule identity.
- Android `DataTransferAcceptanceTest#portableWebsiteRoundTrip` requires the
  registry and runtime. It exercises a test-owned cache document, an edited
  website, stale save rejection and import into a fresh stopped service.

A cache document does not exercise the system picker, external document
providers or actual job scheduling. Those need independent device checks.
