# Group starters

**Store → Get started** offers two reviewed, stopped groups. Tap **Create group**,
then open **My apps**, find the title with the six-character suffix, tap **Start**
and **Open**. Stop the group before managing its files. Removing a group keeps
its data until the user removes the volume.

## Task board

Use **Download Python** if required. The exact Python 3.13.20 registry artifact
runs both workers. The scripts and page are
[app assets](../../android/app/src/main/assets/task-board). No external site,
account, additional pip install or separately hosted page is required.

- The web worker serves the page at the root and accepts GET and PUT on
  `/tasks`. Mutations use the page's custom header. It has no database mount.
- The private worker listens on the group alias `db:9090`. It owns
  `/data/tasks.db`, uses parameterized SQL for values, commits each change and
  returns a JSON list. The accepted operations are list, add, check, uncheck
  and delete. There is no client-supplied SQL or MySQL protocol.
- The board accepts up to 100 tasks and 240 UTF-8 bytes per title. Each request
  fits in 2 KiB. Each worker handles one connection at a time. This is a local
  single-user example. The local HTTP endpoint does not authenticate users.
- If the database is unavailable, the page keeps the last displayed list and
  reports an error. Use **Refresh** when the database is running again. A lost
  response can follow a committed change. Check the current list before retrying.

## Private notes

Import the exact [WASIX binary](../../examples/catalog-seeds/notes-db/README.md)
from Android storage in advanced mode. The **Private notes** starter appears only
when that digest and command are installed. One private journal stores the note.
It has different limits and a different format from Task board.

## Review and execution

A new group gets its own generated identity and scoped data volume. Both
starters use the normal stack preview. The UI checks both artifact digests
and annotates the reviewed plan with the primary service, name, content pins
and web port. The primary marker selects the **Open** action. It conveys no
catalog provenance. The native owner validates the displayed plan again at
creation. No member starts until the user requests it. Guest Internet and
outbound LAN access remain off. Only the web worker publishes guest port
8080 through a dynamically selected loopback port. A group uses two worker
slots. Service start order does not imply database readiness.

See the [integration tests](../verification/2026-12-12-wasmdroid-1.0.md) for the
runtime checks and limits. Production catalog publication and physical device
acceptance have separate requirements.
