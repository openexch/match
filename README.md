# match

The Open Exchange matching engine: a deterministic order matching service that runs as a 3-node [Aeron Cluster](https://github.com/aeron-io/aeron) (Raft). Java 21.

**Status: nightly prerelease** (`v1.0.0-nightly.20261105`). Not for production use.

User documentation (architecture, configuration, operations, API): **https://openexchange.dev/docs**. Release notes: [GitHub Releases](https://github.com/openexch/match/releases).

## Where it fits in v1

| Repo | Role |
|---|---|
| **match** (this repo) | Matching engine cluster |
| [core](https://github.com/openexch/core) | Order and ledger core: order lifecycle, risk, holds and the ledger in one Java Aeron cluster |
| [cluster-kit](https://github.com/openexch/cluster-kit) | Shared cluster machinery used by both engines (lifecycle, ports, auth, snapshot cadence) |
| [cluster-tools](https://github.com/openexch/cluster-tools) | C++ cluster client, ME forwarder, settlement bridge, projectors |
| [tools](https://github.com/openexch/tools) | Probe and test tooling |

The engine consumes order commands from its replicated log, matches them with price-time priority, and publishes trades, order status and book data on cluster egress. It also writes a per-node ME journal (trades, terminals, command outcomes) to an Aeron Archive for downstream consumers.

## Modules

| Module | Contents | Artifact |
|---|---|---|
| `match-common` | Domain types, `FixedPoint` (10^8 scale), SBE schemas and generated codecs, `TransportConfig` | `match-common` jar (published to GitHub Packages for consumers) |
| `match-cluster` | Clustered service, engine, order books, publisher, ME journal, backup agent, bundle capture | `match-cluster/target/match-cluster.jar` (main class `com.match.Main`) |

Other directories: `deploy/` (systemd units, launcher and image for cluster members, see `deploy/README.md`; media driver launcher, OS tuning) and `grafana/` (Prometheus and Grafana starter config for the cluster nodes).

Wire schemas live in `match-common/src/main/resources/sbe/`:

- `order-schema.xml`: schema id 1, version 14 (ingress commands and egress)
- `me-journal-schema.xml`: schema id 4, version 2 (the ME journal stream)

Schema ids are unique across the repos: `sbe-schema-ids.txt` lists every id in use (the same file in core, match, cluster-tools, gateway and tools), and `SbeSchemaIdRegistryTest` (match-common) fails when an id is listed twice or a schema file here is missing from the list or disagrees with its line. Id 3 is the core money journal; the earlier match settlement journal that also used it is gone (nothing wrote it since the ME journal, schema 4). A new schema takes a free id in that file, in every repo, first.

## Minimum trade value

The engine requires each execution to transfer at least one quote atom. In the eight-decimal fixed-point
representation the maker price times the executed quantity must be at least 100,000,000 before scaling.
The check uses the actual quantity after the market buy budget and quantity bounds. The engine never rounds
the debit up. Every resting quantity, including a displayed slice or a partial maker remainder, must also meet
the floor at its own price.

If the next execution or its maker remainder would fall below the floor, the sweep stops at that maker.
The maker keeps its full remaining quantity and queue position. A later taker can still fill it completely.
A blocked taker cannot post a crossed remainder. Earlier executions stand and the unfilled remainder is
cancelled with reason `ZERO_QUOTE` (17). A market order with no executions is rejected for that reason,
including a market IOC. A limit IOC receives a cancellation even when nothing traded. Other unfilled
resting-limit requests are rejected. A fill-or-kill order
uses the same check in its read-only walk and keeps the `FOK_UNFILLABLE` outcome when it cannot fill.
An unmarketable replacement below the floor is rejected before the old order is cancelled.

This policy starts with member generation **g4.0** and requires a clean genesis. Earlier members, logs and
snapshots are incompatible because the same commands can produce different trades and terminal records.
Order and journal layouts are unchanged. The package manifest lists this policy as `nonzero-fill-quote: 1`
under `provides`.

## Worst price of a market order

Every `MARKET` create carries in `price` the worst level it may take: a buy takes no ask above it, a sell no bid
below it. A create with `price` 0 or less is refused as `INVALID`; there is no unbounded market order. The budget
and quantity bounds apply as well.

When the sweep stops at that price with quantity left, the reason is `PROTECTION_PRICE` (18): the order is rejected
when nothing traded and cancelled with its fills otherwise. It is reported in place of `BUDGET_EXHAUSTED` when both
hold; `ZERO_QUOTE` and `MATCH_LIMIT` come first. The order-status price of a market order stays 0.

This policy starts with member generation **g6.0** and requires a clean genesis. Order and journal layouts are
unchanged. The package manifest provides it as `market-worst-price-bound: 1` and requires `market-worst-price-sent`
1..1, a core that sends the price.

## Time limit of immediate orders

A `MARKET`, IOC or FOK create carries in `executeBeforeUs` the last moment it may trade, in microseconds of the epoch;
0 is no limit. The engine compares it with the log time it writes into the command's journal records: an order applied
exactly at the limit trades, one microsecond later it does not. It is then rejected with reason `TOO_LATE` (19),
nothing filled, and the book is not touched. `match_too_late_total` counts these orders.
`match_immediate_without_limit_total` counts the immediate orders admitted without a limit, which only a fired stop
order should be: more of them than the core sent means that the limit was lost on the way.

The limit is judged once, after every other check. A repeat of a command gets the first answer, however late it comes
and whatever limit it carries. A create that was refused because the command ledger was full is judged by the time of
the attempt that is admitted. A negative limit, or a limit on any other command, is refused as `INVALID`.

The field is part of order schema 14. It is not written to the journal or the snapshot; the reason says what happened.

## Behaviour switch

The recorded behaviour version decides the rules and the versions of every egress frame and journal record, never the
build. An `EngineConfig` with the recorded behaviour + 1 (and a higher `configVersion`) switches a running exchange to
it. `maxWireVersion` goes up the same way, by one per command. Neither ever goes down.

A step is accepted only when the leader of the current term runs a member level that has it. Under an older leader
every member refuses it and nobody stops. Under a newer leader, every member whose build does not have it stops with
exit 78 before it records anything. The log carries the leader's level only, so the engine cannot prevent this: before
you send a switch, a higher `maxWireVersion` or a genesis, ask every member for its build and send only when all of
them have the change. A member that stopped meets the entry again at every start; install the leader's build on it.
The first `EngineConfig` (the genesis) is judged by the same rule, and the leader's level counts as 0 before the first
term. This build has behaviour 2 only, so it accepts no switch.

A behaviour is accepted only under a `maxWireVersion` that covers the order schema it writes. Raise `maxWireVersion`
first, or in the command that switches.

The schema version in a frame's header is judged by the recorded `maxWireVersion`. Before a genesis every build takes
14, the lowest order schema of this member generation, for every template. A sender stamps the version of the frames
it receives from the engine, and 14 until the first one; 14 is accepted in every state. It never stamps its own newest
version: frames above `maxWireVersion` are not applied, the command that raises it included. A behaviour or a schema
version is never dropped within a member generation.

This starts with member generation **g7.0** (order schema 14 only, snapshot layout 6) and requires a clean genesis.

## Package manifest

Each published package carries a `manifest.json` (contract 2) that states what the build speaks at run time:

- `provides`: the interface versions the jars serve, printed by
  `java -cp match-cluster.jar com.match.infrastructure.persistence.PackageInterfaces` from the code's own constants
  (order schema 14, ME journal schema 2, behaviour 2, config status format 1, and the rest).
- `requires`: the inclusive version range of each interface the jars read or replay, from `interfaces.json`
  (order schema 14..14, behaviour 2..2, Aeron protocol 1..1, worst price of a market order 1..1). A test holds each range to the decoder's floor and
  ceiling, or the supported behaviour versions, in the code.
- `settings`: the environment variables the member accepts under its `MATCH_` and `ME_` prefixes, from the same
  list its unknown-setting refusal uses.

## Build and test

Requirements: Linux, Java 21, Maven 3.9+.

The build depends on `com.openexchange:cluster-kit` at the version pinned in `pom.xml` (`cluster-kit.version`). It is resolved from GitHub Packages, which requires a token with `read:packages` even for public packages:

```bash
export GITHUB_ACTOR=<your-github-user>
export GITHUB_TOKEN=<token with read:packages>
mvn -B -s .mvn-settings.xml clean verify
```

For the five-minute PR suite use `make test MVN_FLAGS="-B -s .mvn-settings.xml"` or `make fast`. It reuses the JVM within each module and skips cluster and process tests plus the scenarios in `.github/ci/fast.excludes`. Use `make full` for all Maven tests with isolated JVMs. Beside it the `critical` job runs the tests of `.github/critical-tests.txt`, which says why each one is there. A push to main runs the same two jobs. The daily run, a manual run and a release tag require all shards. A red daily run opens an issue, and the next green one closes it. The daily or manual run on main also publishes `match-common` to GitHub Packages: start **CI → Run workflow** on `main` when a consumer cannot wait for the daily run, or before an Edge package of a commit that has none. Add `full-ci` before the next PR push to run them there too.

For local dependencies, install that exact cluster-kit version into `~/.m2` from a cluster-kit checkout and build without `-s .mvn-settings.xml`.

Useful targets:

```bash
mvn -B -s .mvn-settings.xml clean package -DskipTests   # jars only
mvn -s .mvn-settings.xml -pl match-common generate-sources  # regenerate SBE codecs after a schema edit (CI fails on drift)
make determinism       # determinism corpus + snapshot replay suite
make update-goldens    # regenerate determinism goldens after an intentional output change
```

## Running a node

```bash
CLUSTER_NODE=0 \
CLUSTER_ADDRESSES=host0,host1,host2 \
CLUSTER_PORT_BASE=9000 \
CLUSTER_TIME_UNIT=us \
BASE_DIR=/var/lib/match/node0 \
ME_AUTH_KEYS='<keyId>:<CLASS>:<secretHex>::users=*;...' \
ME_AUTH_CREDENTIAL='<keyId>:REPLICA:<secretHex>' \
java -jar match-cluster/target/match-cluster.jar
```

The jar manifest carries the required `Add-Opens`, so a plain `java -jar` works. Aeron needs a writable `/dev/shm` and raised socket buffers (`sudo make tune-persist`, see `deploy/tuning/system-tuning.sh`).

The backup agent runs from the same jar: `java -cp match-cluster/target/match-cluster.jar com.match.infrastructure.persistence.ClusterBackupApp`. It requires `CLUSTER_ADDRESSES`, `CLUSTER_PORT_BASE`, `CLUSTER_PORT_STRIDE`, `BASE_DIR`, `BACKUP_HOST`, `BACKUP_INTERVAL_SEC` (1..86400) and `BACKUP_STALL_EXIT_SEC` (0..86400, 0 disables); a missing or malformed one exits 78.

## Key configuration

All knobs are environment variables (most also accept a system property). The full reference is on the website: https://openexchange.dev/docs (Configuration).

| Variable | Default | Purpose |
|---|---|---|
| `CLUSTER_NODE` | none, required | Member id (a non-negative integer naming a host in `CLUSTER_ADDRESSES`). Missing or malformed refuses the boot (exit 78) |
| `CLUSTER_ADDRESSES` | none, required | Comma-separated member hosts, no empty entry (exit 78 otherwise) |
| `CLUSTER_TIME_UNIT` | none, required | The cluster time unit: exactly `us`, cluster time in microseconds of the epoch (`ms`, any other spelling or an unset value refuse the boot with exit 78). It selects the consensus module's clock; the engine binds the unit the log reports (the snapshot, or the first term event) and a mismatch halts the member (exit 1, `[CLUSTER-TIME] log unit X != configured Y`). Same value on every member. `-Daeron.cluster.clock` must not be set |
| `CLUSTER_PORT_BASE` | none, required | Base port (1..65529); per-member offsets come from cluster-kit `ClusterPorts` (exit 78 otherwise) |
| `CLUSTER_PORT_STRIDE` | none, required | Ports between two members' blocks: `0` when each member has its own host (every host on the same ports), `100` when members share a host. Unset or malformed refuses the boot (exit 78) |
| `BASE_DIR` | none, required | Cluster data directory, an absolute path (exit 78 otherwise) |
| `METRICS_PORT` | computed: `CLUSTER_PORT_BASE + nodeId x CLUSTER_PORT_STRIDE + 6` | `/health`, `/ready`, Prometheus `/metrics`: the same on every host at stride 0. Each answers only a GET of exactly its path with no query and no body (another method 405, a longer path 404, a query or a body 400). Optional; a value that disagrees with the computed port refuses the boot |
| `NODE_HTTP_CPU_SET` | none, required for the HTTP endpoint | the CPUs of `/health`, `/ready` and `/metrics` (a list such as `0-1`), on physical cores the engine does not run on (`CPU_SET` in the deploy files). Without it, or when a core is shared, the member runs, but nothing answers `/health`, `/ready` or `/metrics` |
| `TRANSPORT_CONSENSUS_TERM_LENGTH` | `1m` | The consensus channel's term. Without it the channel took the driver's term (16m): two publications and two images of 48 MB per member of three. A power of two in [64k, 1g]; anything else refuses the boot |
| `ME_AUTH_KEYS` | unset (every session rejected) | Node key table: `keyId:CLASS:secretHex::users=*` entries joined by `;`. Classes: `GATEWAY`, `FORWARDER`, `ADMIN`, `REPLICA`. A malformed table stops the node at boot. Environment only; a set `-Dmatch.auth.keys` property (any value) refuses the start (exit 78), since a property would put the secrets on the process command line |
| `ME_AUTH_CREDENTIAL` | none, required on a member, the backup agent and the bundle capture | Client credential `keyId:CLASS:secretHex`, class `REPLICA`, a key of `ME_AUTH_KEYS`. A member presents it to its peers' archives (log and snapshot replication, the boot's log-start read, the catch-up watchdog's and the follower retention floor's read of the leader's log start); the backup agent to the members; the bundle capture (`BundleCaptureMain`) to the node's archive it replicates from (unset or another class: exit 78 before anything is opened). Unset, another class or not in the member's table refuses the boot (exit 78). It is read from the environment only: a set `-Dmatch.auth.credential` (any value) refuses the start, since a property would put the secret on the process command line |
| `MATCH_ENGINE_FROM_CONFIG` | unset | Removed: engines are created only from the replicated `EngineConfig` message. Any value refuses the boot as an unknown setting (exit 78). Unset it |
| `MATCH_ENGINE_IMPL`, `MATCH_ENGINE_BOOK_CAPACITY` | unset | Removed: the order book implementation and capacity come from the replicated `EngineConfig`. Set, either refuses the boot (exit 78) |
| `SETTLEMENT_JOURNAL_ENABLED` / `SETTLEMENT_JOURNAL_DIR` | `false` / none | Enables the ME journal; the directory must be on disk, not tmpfs |
| `SETTLEMENT_JOURNAL_READER_KEY_IDS` | none, required when the journal is enabled | Comma list of the `GATEWAY` key ids of `ME_AUTH_KEYS` that may read the ME journal archive: the settlement bridge's and the market data reader's keys. Any other `GATEWAY` key is rejected at connect. Unset, malformed, or naming a key that is not in `ME_AUTH_KEYS` or not of class `GATEWAY` refuses the boot (exit 78). A key listed here can replay every trade in the settlement journal, with the user ids and order ids of taker and maker: give one only to a process trusted with them. The market data reader holds one |
| `SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS` | none, required when the journal is enabled | Comma list of the ids of `SETTLEMENT_JOURNAL_READER_KEY_IDS` that the settlement bridges present. The archive runs at most 24 replays and keeps 8 for these keys: a replay request of another reader is refused once 16 are taken. Unset, malformed, naming a key twice or one that is not a reader's refuses the boot (exit 78) |
| `SETTLEMENT_JOURNAL_ARCHIVE_BIND` | `localhost` | Listen address of the ME journal archive (port base + id x stride + 10). Off-host readers need the member's own cluster address. A wildcard (`0.0.0.0`, `::`, `*`, set but empty) refuses the boot (exit 78), as does a wildcard member address in `CLUSTER_ADDRESSES`. The port must be reachable only from the settlement bridge and market data hosts |
| `SNAPSHOT_LOG_BYTES`, `SNAPSHOT_INTERVAL_MINUTES`, `SNAPSHOT_PRUNE_ENABLED` | see cluster-kit | Snapshot cadence and log pruning (shared with the core) |
| `TRANSPORT_DRIVER_MODE` | `embedded` | `external` connects to a standalone media driver (`deploy/media-driver/launch-driver.sh`, or the cluster-tools `aeronmd@.service` under systemd) |
| `TRANSPORT_IDLE_MODE`, `TRANSPORT_MTU`, `TRANSPORT_TERM_LENGTH` | see `TransportConfig` | Aeron transport tuning |
| `TRANSPORT_INTERFACE` | removed | No longer read: set at all, it refuses the boot with exit 78. A client session keeps the send address of the leader that opened it, so a member's own address there left the next leader unable to reach any client after a leader change. The host's routes choose the send address; on a host with several addresses a member still listens only on its `CLUSTER_ADDRESSES` entry |
| `TRANSPORT_DRIVER_CLIENT_LIVENESS_MS` | `5000` | Embedded mode: the driver's client liveness timeout (1000..600000), also the longest whole-process pause a node survives (after a longer stall the node exits 1 for a supervised restart). External mode: `aeron.client.liveness.timeout` in `deploy/media-driver/driver.properties` |
| `TRANSPORT_DRIVER_PUBLICATION_UNBLOCK_MS` | `10000` | Embedded mode: the driver's publication unblock timeout (2000..1200000); must exceed `TRANSPORT_DRIVER_CLIENT_LIVENESS_MS` or the node refuses to boot. External mode: `aeron.publication.unblock.timeout` |

Invalid values are refused at startup rather than silently defaulted.

The jar takes no argument: one refuses the boot with exit 78 (the arguments are not printed). A `MATCH_*` or `ME_*` environment variable or `match.*` system property the jar does not read (a misspelt name, another process's setting) refuses the boot with exit 78, one line naming every such name and the names the jar reads, never a value. The list is `match-cluster/src/main/java/com/match/MatchSettingNames.java`; `match-launch` unsets its own `MATCH_JAR` before the JVM starts. A process manager that passes its whole environment to the engine must leave its own `MATCH_*` and `ME_*` names out.

### Process lifecycle

The node's lifecycle is cluster-kit's `EngineLifecycle.installMember`, the first thing the process does. Every setting it reads is required, with no default: unset, malformed or out of range refuses the boot with exit 78 and one line, `[LIFECYCLE] REFUSED <reason>`, before anything is registered or written. That covers the settings below, `CLUSTER_PORT_STRIDE`, the rejoin, leader-elect and catch-up settings and the retention floor's settings under "Log retention and catch-up". The deploy value is what `deploy/env/cluster.env.example` sets.

| Variable | Default | Purpose |
|---|---|---|
| `ENGINE_SHUTDOWN_TIMEOUT_MS` | none, required (deploy `4000`) | bound on the close after SIGTERM |
| `ENGINE_FATAL_EXIT_GRACE_MS` | none, required (deploy `5000`) | bound on the close after a fatal fault before the process halts |
| `TRANSPORT_EXTERNAL_DRIVER_TIMEOUT_MS` | none, required (deploy `30000`) | how long an external-driver node waits for its media driver |
| `ENGINE_QUORUM_WAIT_MS` | none, required (deploy `120000`) | a node that sees no leader this long after its consensus module started exits 1 |
| `ENGINE_REJOIN_WAIT_MS` | none, required (deploy `60000`) | a node that knew a leader and has none this long while a quorum is reachable exits 1 for a supervised restart; must exceed `ENGINE_REJOIN_PEER_WINDOW_MS` |

### Archive boot: record checksums, tail repair, host restart

Every archive a member launches, the cluster archive and the settlement journal archive, passes cluster-kit's `ArchiveBoot` before any launch: CRC-32C record checksums, the profile's file sync level, an exclusive lock on the directory, the repair of a torn tail after a hard stop, and after a host restart (another kernel boot id) a check of the newest segments. A shape it cannot explain refuses the boot with exit 78 and one line, `[ARCHIVE-TAIL] REFUSED reason=<NAME> ... step=<manual step>`; no refused boot changes a file. Archive directories written by an earlier build have no format marker and are refused (`ARCHIVE_NO_CHECKSUM_MARKER`): such a member starts from an empty directory. The JVM needs `--add-opens java.base/java.util.zip=ALL-UNNAMED` (the launcher passes it).

| Variable | Default | Purpose |
|---|---|---|
| `ARCHIVE_FILE_SYNC_LEVEL` | none, required | `0`, `1` or `2`: the file sync level of the cluster archive and the consensus module; the settlement journal archive runs at least at 1 |
| `ARCHIVE_HOST_RESTART_VERIFY` | none, required | `recent` (the newest segments) or `all`: what is checked after a host restart |
| `ARCHIVE_HOST_RESTART_MIN_SEGMENTS` | none, required | `1..1024`: how many newest segments `recent` checks at least |
| `ARCHIVE_EVIDENCE_MAX_BYTES` | none, required | `0..2^40`: the bound on removed bytes kept as evidence in `oe-tail-evidence/` beside the archive |

At level 0 a member whose host restarted cuts its log at the first lost write, rejoins and catches up, and stays flagged until an operator acknowledges the possible loss with `java -cp <jar> com.openexchange.cluster.ArchiveLossAck <archiveDir> --operator <name> --note <text>`: while `oe-host-restart-loss.pending` exists, `/metrics` carries `match_archive_host_restart_loss_unacked{archive="match"} 1` and `/health` an `archive_host_restart_loss:` text; readiness is unchanged. A cut of the settlement journal after a host restart is refused (`HOST_RESTART_CUT_UNSUPPORTED_KIND`, reseed the member). `/metrics` also carries this boot's counts, labelled `archive` (`match`, `match-journal`) and `kind`: `match_archive_tail_repairs_total`, `_tail_stop_set_total`, `_host_restart_verifications_total`, `_host_restart_cuts_total`, `_host_restart_cut_bytes_total`, and the gauge `match_archive_host_restart_cut_position{archive,recording}`. Every repair is recorded in `oe-tail-repairs.log` in the archive directory.

### Archive access

Both archives a member launches authenticate every control session and authorise every request; Aeron's default
would let any host that reaches a control port purge, truncate, detach, delete or migrate recordings.

| Archive | Port (offset) | Owner (any request) | Remote readers | Other sessions |
|---|---|---|---|---|
| member cluster archive | +1 | the member's own clients (consensus module, service container, snapshot check, log pruner, catch-up watchdog) | `REPLICA` key of `ME_AUTH_KEYS`: a peer member's archive replicating log or snapshots, a peer's catch-up watchdog and follower retention floor reading the leader's log start, the bundle capture, the backup agent | rejected, a session with no credential included |
| settlement journal archive | +10 | the member's journal writer and journal retention, over IPC (the archive's local control channel) | the `GATEWAY` keys named in `SETTLEMENT_JOURNAL_READER_KEY_IDS`: the settlement bridge, the market data reader | rejected, as is every other `GATEWAY` key |

The owner credential is 32 random bytes the member draws at boot for each archive, configured nowhere. The member's
own clients send it in their connect requests over IPC (the member archive's and the journal archive's local control
channels), never over the network. IPC is the media driver's shared memory: any client of the same media driver can
subscribe to those control streams, read the owner credential and connect as the owner (purge, truncate, delete).
Aeron's archive authenticator sees only the presented bytes, so no check in the member can tell the copy from the
original. **Deploy rule: the member's media driver directory (`AERON_DIR` of `match-member.service`) is used by the
member only.** No other unit, tool or process attaches to it, the member's own diagnostics included; a process that
needs Aeron on the member's host runs its own driver. `deploy/render-verify.sh` fails a render in which any other unit
or env file names that directory or binds to the member's driver unit. A reader may list, query and replay recordings (`ArchiveId`, `KeepAlive`, `Replay`,
`BoundedReplay`, `ListRecordings`, `ListRecordingsForUri`, `ListRecording`,
`ListRecordingSubscriptions`, `FindLastMatchingRecording`, `RecordingPosition`, `StartPosition`, `StopPosition`,
`MaxRecordedPosition`); every other request answers `UNAUTHORISED_ACTION`, `StopReplay` and `StopAllReplays`
included (a replay session id is not bound to the session that started it, so a reader could otherwise stop another
reader's replay). A reader's replay ends when it closes its replay subscription or reaches the bounded replay's
limit; Aeron's replication and the backup agent send `StopReplay` without waiting for the answer, so its refusal
changes nothing for them. Any other credential, class or secret is rejected at connect.

Remote readers send a six-byte hello containing the protocol version, class and key ID. They answer a fresh
Archive challenge with HMAC-SHA256. Archive sessions, ordinary cluster sessions and the backup agent's consensus
queries use separate proof domains: a proof for one never answers another, and no secret is sent.
Deploy members, archive clients, backup binaries and bundle tools together. Older static Archive credentials
are rejected, and members and a backup agent of different releases cannot complete a backup query with each other:
replace them together. Rotate the keys when upgrading. Archive traffic remains unencrypted: keep it on the private
network.

Operator tools that purge or migrate
through the archive control protocol from outside the member are refused; the member's own pruner and journal
retention do that work.

`/metrics` carries each archive's counters, labelled `archive` (`member`, `journal`):
`match_archive_auth_owner_sessions_total`, `_reader_sessions_total`, `_rejected_sessions_total` (rejected at
connect) and `_denied_requests_total` (`UNAUTHORISED_ACTION`). `match_archive_replays_refused_total` (journal archive)
counts the replay requests of readers other than the settlement bridge that found only the bridge's replay slots left;
the archive answers them with `UNAUTHORISED_ACTION` too, and the reader asks again after its backoff.

Refused requests and unreadable frames do not end the member, however often a client repeats them.
`match_archive_refused_requests_total` counts the requests the archives refused and reported (not authorised, on
another connection's session, or on no session) and the control sessions they ended (login rejected or too late).
`match_malformed_client_frames_total` counts the frames of the archives' control streams, the cluster's ingress and
its consensus stream that could not be read, and the connect requests whose response channel or client name cannot be used;
with the embedded driver, `match_driver_refused_channels_total` counts the channels the member's own media driver
refused and the streams of the member a receiver refused. Each kind is logged at most every 10 seconds. `match_aeron_errors_total` counts the member's own errors; it
leaves these out, as does the exit after 200 consecutive identical errors. Text a client sent is logged on one line, cut to
300 characters, with every character outside printable ASCII replaced.

Aeron also keeps each distinct error in a buffer of its own in the mark files, 1 MB each, and prints an error with its
stack trace once that buffer is full. The member turns this printing off (`aeron.fallback.logger=no_op`, whatever the
start sets): its log has every error of the member itself. The buffers can fill with what clients sent, so read the
log and `match_aeron_errors_total`, not the buffers.

A member never runs on without one of its agents (archive, consensus module, service container, media driver, journal
writer). A Java `Error` in one of them, an `OutOfMemoryError` for example, halts the process at once with exit 4 and one line
naming the agent and the error; nothing is closed first. An agent whose thread ends for any other reason is a fatal
fault (exit 1). The deploy units restart both.

### Log retention and catch-up

The pruner and the cluster watchdogs come from cluster-kit; the engine arms them on every node in both driver modes, with no setting of its own. Every setting below is required (no default): unset, malformed or out of range refuses the boot with exit 78 (see "Process lifecycle"). The retention floor applies when `SNAPSHOT_PRUNE_ENABLED` is on (the default). Details in cluster-kit's README ("Log retention and a member that was away", "Rejoin and peer reachability").

| Variable | Default | Purpose |
|---|---|---|
| `RETENTION_FLOOR` | none, required (deploy `apply`) | `apply`: a member never purges log that another member may still need (the leader holds its purge at the lowest member position, a follower at the leader's log start). `report` only logs the floor |
| `RETENTION_MEMBER_WAIT_MS` | none, required (deploy `1800000`) | how long the floor waits for a member that does not move before the purge goes on without it (1000..604800000) |
| `RETENTION_MEMBER_WAIT_BYTES` | none, required (deploy `2147483648`) | how far behind the newest snapshot a member may fall before the floor stops waiting for it (1048576..1099511627776) |
| `RETENTION_PROBE_TIMEOUT_MS` | none, required (deploy `5000`) | bound on one read of the leader's log start from the leader's archive (100..60000) |
| `RETENTION_RECHECK_MAX_MS` | none, required (deploy `60000`) | longest wait between re-checks of a retention floor that stopped the last purge pass; a floor that rose is purged behind at once, without a new snapshot (1000..3600000) |
| `RETENTION_OFFBOX` | none, required (deploy `off`) | `required`: the purge never passes this member's off-box watermark (the position up to which the log is durably stored off the cluster's hosts), and a watermark that is missing, invalid, from another cluster or above the commit position holds the whole log until a correct one is set or an operator releases it. `report`: evaluated, logged and exported, not applied. `off` with a watermark file present refuses the start |
| `RETENTION_OFFBOX_ALARM_BYTES` | none, required (deploy `2147483648`) | log bytes held for the off-box copy above which every purge pass prints a CRITICAL line; an alarm, not a limit (1048576..1099511627776) |
| `RETENTION_OFFBOX_STALE_MS` | none, required (deploy `3600000`) | age of the watermark file above which every purge pass prints a CRITICAL line; it does not change the floor (1000..604800000) |
| `ENGINE_CATCHUP_REFUSALS` | none, required (deploy `3`) | failed catch-up attempts in a row after which a member reads the leader's log start; a member below it exits 1 (1..1000) |
| `ENGINE_CATCHUP_REFUSAL_WAIT_MS` | none, required (deploy `30000`) | the time bound next to the count: catch-up failing this long triggers the same check (1000..3600000) |
| `ENGINE_REJOIN_PEER_WINDOW_MS` | none, required (deploy `10000`) | how long a gap in the evidence of a reachable quorum is bridged before the rejoin watchdog's clock is cleared (1000..600000); keep it at or above the driver's publication connection timeout. `ENGINE_REJOIN_WAIT_MS` must exceed it or the boot refuses |
| `ENGINE_LEADER_ELECT_WAIT_MS` | none, required (deploy `300000`) | how long a leader elect may stay in LEADER_LOG_REPLICATION or LEADER_READY (Aeron gives these no timeout) while a quorum of members is reachable before it exits 1 for a supervised restart (10000..3600000); must exceed `ENGINE_REJOIN_PEER_WINDOW_MS` |
| `ENGINE_REJOIN_PROBE_TERM_LENGTH` | none, required (deploy `65536`) | term length in bytes of the rejoin watchdog's idle peer probe publications, opened sparse on their own term instead of the consensus channel's (a power of two, 65536..1073741824) |
| `ENGINE_REJOIN_PROBE_STREAM_ID` | none, required (deploy `4306`) | stream id of the rejoin watchdog's participation subscription on each member's own consensus endpoint, opened once the consensus module runs; the peer probes publish to it, so a member still loading its snapshot reads unreachable to its peers (1..2147483647, must differ from the consensus stream id; use the same value on every member) |

#### A copy off the cluster's hosts (`RETENTION_OFFBOX`)

With `RETENTION_OFFBOX=required` a member purges to the lowest of its own floor, the retention floor and its off-box watermark: the position, in bytes of the cluster log, up to which the log is durably stored off every host of the cluster. The watermark is a file on the member (`<clusterDir>/retention/offbox-watermark`) written by a command run on that member's host; this jar carries it:

```
java -cp match-cluster.jar com.openexchange.cluster.OffBoxWatermarkTool set --cluster-dir <dir> --engine match --cluster-id <n> --genesis-id <g> --log-position-bytes <p> --source <name>
```

`release`, `show` and `clear` are the other commands; the file format, the states and the exit codes are in the cluster-kit README. A lost, invalid or foreign watermark, or one above the member's commit position, holds the whole log: there is no wait and no give-up, only a correct `set` or an operator's `release`. `/ready` stays 200 while a member holds; the hold is the pruner's error, a CRITICAL line on every purge pass, and the gauges `match_retention_offbox_mode`, `match_retention_offbox_state`, `match_retention_offbox_position_bytes`, `match_retention_offbox_held_bytes`, `match_retention_offbox_age_ms` and `match_retention_offbox_released_bytes`. The file must carry `engine=match`, the member's cluster id and the `genesisId` of its recorded `EngineConfig` (the ME epoch). A cluster before its genesis records no genesis id, so under `required` it is unbound and holds its log until the genesis `EngineConfig` is recorded.

Turn it on only when every member runs a build that knows the setting: write the watermark on every member, then restart each with `RETENTION_OFFBOX=required`. To turn it off, `clear` the file on the member and restart with `off`; `off` with a file present refuses the start (exit 1).

#### ME journal retention

Each member purges its own ME journal recordings, below what every registered reader has applied. The code is cluster-kit's journal retention (`journal.JournalRetention`, the same class the core runs for its journals); it runs inside the member on its own thread (`journal-retention`) with its own session on the journal archive. Outside processes only deliver the readers' cursors. The journal's name in settings, reader files and metrics is `settlement`.

The journal has two readers: `ct-bridge`, the settlement bridge that feeds every record to the core (its cursor is the lowest applied journal seq over the core members, `core_feed_cursor`, since the bridges keep no cursor of their own), and `oe-marketdata`, the public market data writer (`md_journal_seq`). Each cursor reaches every member through the reader tool below. `ct-bridge` is the one the money path depends on: any mode but `off` must list it among the required readers. The engine also declares `ct-bridge` release-forbidden in code (`MatchJournalProfiles.RELEASE_FORBIDDEN`, passed to the kit as `JournalRetention.Settings.releaseForbidden`; no setting changes it): its records are purged only once it applied them, never on an operator's `release`, and it is required whatever `JOURNAL_RETENTION_REQUIRED_READERS_SETTLEMENT` says.

| Variable | Default | Description |
|---|---|---|
| `JOURNAL_RETENTION_SETTLEMENT` | none, required (deploy `off`) | `off`: nothing of the journal is ever purged. `report`: evaluated, logged and exported, nothing purged. `readers`: the member purges behind its registered readers. Anything but `off` on a member with `SETTLEMENT_JOURNAL_ENABLED` unset refuses the start |
| `JOURNAL_RETENTION_REQUIRED_READERS_SETTLEMENT` | none, required (deploy `ct-bridge,oe-marketdata`) | reader names, separated by commas, that must have a valid file; one that has none holds the journal. `none` names no reader and is accepted only with `off`: the journal carries the fills the core settles, so any other mode needs a set that includes `ct-bridge` (the settlement bridge's reader), or the start is refused with exit 78 (`[JOURNAL-RETENTION] REFUSED ...`). An empty value is refused |
| `JOURNAL_RETENTION_POLL_MS` | none, required (deploy `60000`) | interval between two passes (1000..3600000) |
| `JOURNAL_RETENTION_PASS_TIMEOUT_MS` | none, required (deploy `10000`) | budget of one pass (1000..600000) |
| `JOURNAL_RETENTION_ALARM_BYTES` | none, required (deploy `2147483648`) | journal bytes a member holds above which every pass prints a CRITICAL line; an alarm, not a limit (1048576..1099511627776) |
| `JOURNAL_RETENTION_STALE_MS` | none, required (deploy `3600000`) | age of the oldest reader file above which every pass prints a CRITICAL line; it does not change the bound (1000..604800000) |
| `TRANSPORT_JOURNAL_SEGMENT_LENGTH` | `64m` | segment file length of the journal archive: the unit of what a purge deletes. A power of two in 64k..1g, not below `TRANSPORT_JOURNAL_TERM_LENGTH` |

A missing or bad value refuses the start with exit 78, before anything is launched. A reader is registered, and its cursor delivered, by a command run on the member's host against that member's cluster directory; this jar carries it:

```
java -cp match-cluster.jar com.openexchange.cluster.journal.JournalReaderTool set --cluster-dir <clusterDir> --engine match --cluster-id <n> --genesis-id <g> --journal settlement --reader <name> --applied-journal-seq <s> --source <name>
```

It says: this reader has durably applied every record of epoch `<g>` with `journalSeq` at or below `<s>`. `<g>` is the `genesisId` of the recorded `EngineConfig`, the `meEpoch` every journal record carries (`match_engine_me_epoch`; compare it as text). Registering is the first `set` (0 is legal) and is done before the reader first starts; a reader with no file is not protected. `release`, `clear-release`, `remove` and `show` are the other commands; the file format, the states and the exit codes are in the cluster-kit README ("Journal retention").

| Command or state | On the settlement journal |
|---|---|
| `release --reader ct-bridge` | refused, exit 65, once the member has run a retention pass (each pass writes the declaration to `<clusterDir>/retention/journal-release-forbidden/settlement`). Before the first pass the tool cannot tell and writes the release; the member then holds the journal (`RELEASE_FORBIDDEN`) |
| `remove --reader ct-bridge` | refused, exit 65, on the same declaration, with one exception: a valid `ct-bridge` file left from another genesis (`FOREIGN`) is removed when `--genesis-id` is the member's current genesis and equals the declaration's `genesis_id`, and the declaration is fresh (written after the file and at most three pass intervals ago; otherwise 65 "declaration stale, retry after the next pass"). Then `set` `ct-bridge` for the current genesis to the journalSeq it has really applied there (0 if none), never the old file's value. A `ct-bridge` file removed before the first pass or deleted by hand holds the journal (`MISSING`) |
| `RELEASE_FORBIDDEN` (state 11) | the `ct-bridge` file carries a release, from the tool or edited by hand: the member holds the journal and purges nothing, with a CRITICAL line on every pass, a `journal-retention:` text on `/health` and `match_journal_retention_state` 11. It clears when `clear-release` drops the release or `ct-bridge`'s applied journalSeq reaches it |
| `clear-release --cluster-dir <clusterDir> --genesis-id <g> --journal settlement --reader <name> --reason <text>` | drops the reader's release and keeps its applied journalSeq exactly (never raises it); exit 65 when the file carries no release. The way out of `RELEASE_FORBIDDEN` |
| `release` or `remove` of `oe-marketdata` | as before: the bound is `max(applied, released)` for that reader |

What a member deletes: whole segments of its active recording below the greatest segment base whose first record every reader has applied, never the two whole segments below the head; and a stopped recording (an earlier process run) whole, once every reader has applied its last record and a newer recording carries the member's journal tail. The epoch is checked three ways: the reader file, the member's recorded genesis id and the `meEpoch` in the records must agree. A recording of another epoch is never touched; one that starts in another epoch is reported as an anomaly and not purged. With `RETENTION_OFFBOX=required` no record is purged whose `egressSeq` is above the member's off-box watermark.

A member holds its journal (purges nothing) when no reader is registered, a required reader or `ct-bridge` has no file, the `ct-bridge` file carries a release, a file is invalid or names another engine, cluster, genesis or journal, a reader's cursor is above the member's own journal tail, the member has no recorded genesis id (before the genesis), or the off-box watermark is required and not valid. A reader that stops moving holds the journal too: nothing gives up for it, and only an operator's `release` or `remove` moves past it, never for `ct-bridge`: a stalled settlement bridge holds the journal until it applies. A hold is a `journal-retention:` text on `/health` under `readers` and a line in the log: a CRITICAL line on every pass for a file that is invalid, foreign or carries a release; for a reader without a file one line when it begins, one an hour and one when the file is there, CRITICAL only when a file the member has seen is gone under `readers`, a WARNING under `readers` before the reader has registered, and information under `report`, which purges nothing in any case; `/ready` is unchanged. Gauges, each labelled `journal="settlement"`: `match_journal_retention_mode`, `_state`, `_safe_seq`, `_tail_seq`, `_retained_bytes`, `_recordings`, `_recordings_foreign`, `_recordings_anomaly`, `_oldest_reader_age_ms`, `_purged_bytes_total`, `_purge_failures_total`, `_pass_failures_total`, `_last_pass_age_ms`, per reader `_reader_applied_seq` and `_reader_released_seq`, and the thread's `match_journal_retention_agent_state` (1 running).

The readers of the ME journal are the settlement bridges (their applied cursor is the core's `core_feed_cursor`) and the market data service (`md_journal_seq`). Turn the mode on in this order: register every reader on every member and keep its cursor delivered; `report` on every member and check `state` 0 and `safe_seq` near the readers' cursors; then `readers`, one member at a time.

The engine's earlier retention command (`com.match.infrastructure.journal.JournalRetention`) and the files it read (`journal-head.dat`, `journal-checkpoints-v2.dat`) are gone: the recording is its own index. Files of those names left in a journal directory are no longer written or read and can be deleted.

### Stalls, snapshot time and log lines

`/metrics` carries the counters Aeron keeps for this member's slowest work cycle and slowest snapshot, read by the cluster-kit's `StallMetrics` on a thread of its own (once a second, from a read-only mapping of the media driver's counters file; both driver modes). Durations are seconds.

| Series | What |
|---|---|
| `match_consensus_module_max_cycle_time_seconds`, `match_consensus_module_cycle_time_exceeded_total` | the consensus module's work cycle: the maximum since it started, and the cycles over its threshold |
| `match_service_max_cycle_time_seconds`, `match_service_cycle_time_exceeded_total` | the clustered service's work cycle |
| `match_snapshot_total_max_duration_seconds`, `match_snapshot_total_duration_exceeded_total` | a snapshot as the consensus module times it |
| `match_snapshot_service_max_duration_seconds`, `match_snapshot_service_duration_exceeded_total` | the service's snapshot as its container times it |
| `match_driver_{conductor,sender,receiver}_max_cycle_time_seconds`, `match_driver_{conductor,sender,receiver}_cycle_time_exceeded_total` | the media driver's agents |
| `match_archive_max_cycle_time_seconds{archive_id,agent}`, `match_archive_cycle_time_exceeded_total{archive_id,agent}` | each archive agent: the cluster's archive and the settlement journal's |

Each maximum `M_seconds` has `M_recent_seconds` (the maximum when it rose within the last 300 s, else 0) and `M_last_rise_age_seconds` (seconds since it last rose, -1 when not since the member began to sample). Each count `C_total` has `C_recent` (its rise over the last 300 one-second samples) and `C_last_age_seconds`. `match_stall_sampler_age_seconds` is the time since the counters were last read. The service's own timing of its last snapshot is `match_snapshot_last_serialize_seconds`, `match_snapshot_last_offer_seconds` and `match_snapshot_last_record_seconds` (-1 before the first), next to `match_snapshot_age_seconds`: while the service thread is in the snapshot it applies no command.

`match_command_ledger_tombstone_ranges` and `match_command_ledger_floors` are the released order ids the durable command ledger keeps, as merged ranges and as per-order floors. Each member reports its own; every snapshot carries them, so a count that keeps rising makes snapshots larger.

What a line a member writes starts with depends on where it goes. In the systemd journal it is the priority, `<4>[SNAPSHOT] ...`, which systemd takes off and stores: 2 for `CRITICAL` and `FATAL`, 3 for `ERROR`, 4 for `WARN` and `WARNING`, 6 for `INFO` and for a line without a level, 7 for `DEBUG`. The time is not written, the journal has it, and a level word that only repeats the priority is left out; `CRITICAL` and `FATAL` stay. A line of a stack trace has the priority of the line above it. `journalctl -p warning` shows the warnings and everything above them. Anywhere else (a terminal, a file, a container's log) a line starts with its time in ISO-8601 UTC with milliseconds: `2026-11-27T11:44:31.654Z [INFO ] AeronCluster - ...` from the logger, `2026-11-27T11:44:31.654Z [SNAPSHOT] ...` for the tagged lines. There the frames of a stack trace and its `Caused by:` lines carry none and belong to the line above them; the head line of a printed trace has its time, and the text after the time is unchanged.

## Load testing

Orders reach the engine only as the core's durable commands, so load is driven through the core: the order load generator `core-loadgen` in [openexch/core](https://github.com/openexch/core).

## Further reading in this repo

- `docs/settlement-journal-semantics.md`: when the journal emits a terminal for an amend
- `docs/ingress-apply-failures.md`: decode failures versus application faults

## Contributing and security

See [CONTRIBUTING.md](CONTRIBUTING.md). Report vulnerabilities privately as described in the [security policy](https://github.com/openexch/.github/blob/main/SECURITY.md).

## License

[Apache License 2.0](LICENSE).
