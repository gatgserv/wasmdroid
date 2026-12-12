# Service tools

Open **My apps → Details** on an individual service. Stack members remain under
their group controller. The app displays **Health**, **Schedule**, **Updates**
for public registry services, and **Duplicate**.

## Health and resource history

The worker card already requests a generation-fenced process sample about every
two seconds while visible. The same response now feeds **Health**. A good reply
means the worker control channel responds. A chart retains up to 60 readings
from the current visible run in memory. A failed read, different worker,
disposed card or new visibility interval starts a fresh series. Missing values
break the line. Memory uses MiB and CPU uses the interval between consecutive
monotonic samples. A busy logical core measures 100%. See the
[measurement contract](driver-and-resources.md).

For a web app, **Start web checks** opts into a separate HTTP check. While the
panel stays visible, the app requests a current browser lease for the published
worker generation. It sends a bodyless HEAD request for the root path to the
leased numeric loopback address, with a two-second connect limit and three-second
status-line deadline. It reads at most 512 bytes, follows no redirects and sends
no cookies or credentials. The next check follows a 15-second delay. A web app
may legitimately return HTTP 405 for HEAD. No check restarts the service.

## Schedule

**Choose start time** applies to a created or exited service. **Choose stop
time** applies to a running worker. Review the displayed date, time and time
zone before scheduling. The time picker selects the next occurrence of the
chosen local time. Each request is a single action fixed to the reviewed
instant. To change it, cancel the previous schedule first.

WasmDroid uses [user-authorized Android exact alarms](https://developer.android.com/develop/background-work/services/alarms)
to deliver the requested action to the
[foreground service](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start).
On Android 12 and later, special access to Alarms & reminders is optional.
WasmDroid opens system settings only when requested. A permission change
never schedules a service on its own.

An immutable PendingIntent identifies the private coordinator, an opaque
single-use nonce and the individual service. Actor-owned private settings hold
the reviewed state fingerprint, boot counter, time, action and matching nonce.
No arguments, environment values or file contents enter this record. The
fingerprint covers application lineage, version, run authority, Stop all epoch,
active worker generation and changing ownership. The owner consumes the record
before launch or stop and checks the current state again. Changed state, stale
nonce, different boot, missing permission or missing boot identity deny delivery.
Delivery more than 15 minutes late is discarded. Removing the app cancels its
alarm. **Stop all** invalidates every action. A reboot or revocation of exact
alarm access can cancel delivery. Re-arm explicitly after reviewing the state.
A scheduled time does not guarantee OS delivery or guest startup.

## Update and roll back

1. **Check for updates** resolves the registry's default release for the exact
   namespace and package. Only a higher stable semantic version qualifies.
   A prerelease default or a build metadata change does not qualify.
2. **Download release** uses the existing package installer. The reviewed
   digest must match the installed file before switching. The running service
   remains on its current package while downloading.
3. Stop the service and cancel any pending schedule. Back up writable volumes
   and verify you trust the release with current arguments, environment and
   mounted files. Review the exact version and SHA-256, then choose **Update**.
4. A stopped service can use **Review rollback** to switch to its previous
   package. This never undoes writes to mounted data. A database schema change
   may require a separate restore from backup.

The supervisor reserves the service against workers and competing data work.
The native engine verifies the target WebC graph with the offline verifier,
retaining the CAS installation lease. A single SQLite transaction rechecks the
actual identity, revision, current and target digests, package, runner, command,
endpoint, idle authority, volume references and the exact rollback pin when
applicable. Catalog pins remain enforced. The operation retains the existing
settings and mounted volumes, disables both outbound grants, boot and restart
policies, clears run intent and chooses automatic phone ports. It creates a new
website identity. Old browser data and shortcuts become inaccessible. A switch
never starts a process.

Schema 8 keeps one previous package under a foreign key in **service_rollback**.
An ordinary crashed-worker retry retains the pin through the browser identity.
The next switch replaces the pin and removal releases it. Earlier packages can
be uninstalled once no service, rollback pin or dependency uses them. The
release event contains the revision and operation type only.

## Duplicate

**Review copy** opens a new private configuration draft. It keeps the package,
endpoint, command, terminal mode, timeout, app ports and private networking
mode. It uses automatic host ports and omits mounts, working paths, user
arguments, environment values, arbitrary labels and existing automation. Both
outbound grants start off. Review the copy and supply required settings
before saving. Saving creates a new service and leaves it stopped.

## Acceptance

- Run the Rust service_releases, browser_identity, browser_origins,
  group_network_permissions and stack_updates suites. Check migration from
  older databases, hash rejection, rollback retention and early startup fences.
- Run the Android ServiceToolsTest class with the standard runtime build. Its
  local HTTP responder requires the standard test app Internet permission.
- On a selected device, verify scheduling with and without alarm access,
  cancellation, a changed service, reboot, a missed time and real delivery.
  Verify visible-only history and web checks across a worker restart.
- Try two compatible installed releases with a test-owned mounted dataset. Check
  that update and rollback leave the app stopped and data intact, clear grants
  and require a fresh profile. Verify that a copy starts with private fields
  empty. These device checks require separate evidence.
