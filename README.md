# match

The Open Exchange matching engine: a deterministic order matching service that runs as a 3-node [Aeron Cluster](https://github.com/aeron-io/aeron) (Raft). Java 21.

**Status: prerelease.** The current one is on the [releases page](https://github.com/openexch/match/releases). Not for production use.

User documentation (architecture, configuration, operations, API): **https://openexchange.dev/docs**.

## Where it fits in v1

| Repo | Role |
|---|---|
| **match** (this repo) | Matching engine cluster |
| [core](https://github.com/openexch/core) | Order and ledger core: order lifecycle, risk, holds and the ledger in one Java Aeron cluster |
| [cluster-kit](https://github.com/openexch/cluster-kit) | Shared cluster machinery used by both engines (lifecycle, ports, auth, snapshot cadence) |
| [cluster-tools](https://github.com/openexch/cluster-tools) | C++ cluster client, ME forwarder, settlement bridge, projectors |
| [gateway](https://github.com/openexch/gateway) | REST API, WebSocket streams, market data and order history (C++) |
| [tools](https://github.com/openexch/tools) | Probe and test tooling |
| [trading-ui](https://github.com/openexch/trading-ui) | Web trading screen |
| [openexchange](https://github.com/openexch/openexchange) | The whole exchange on one machine with Docker Compose, for evaluation |

The engine consumes order commands from its replicated log, matches them with price-time priority, and publishes each market's book and last trade on its market data stream. It also writes a per-node ME journal (trades, terminals, command outcomes) to an Aeron Archive for downstream consumers.

## Modules

| Module | Contents | Artifact |
|---|---|---|
| `match-common` | Domain types, `FixedPoint` (10^8 scale), SBE schemas and generated codecs, `TransportConfig` | `match-common` jar (published to GitHub Packages for consumers) |
| `match-cluster` | Clustered service, engine, order books, publisher, ME journal, bundle capture | `match-cluster/target/match-cluster.jar` (main class `com.match.Main`) |

Other directories: `deploy/` (systemd units, launcher and image for cluster members, see `deploy/README.md`; media driver settings, OS tuning) and `grafana/` (Prometheus and Grafana starter config for the cluster nodes).

Wire schemas live in `match-common/src/main/resources/sbe/`:

- `order-schema.xml`: schema id 1, version 15 (ingress commands, cluster egress and the market data stream)
- `me-journal-schema.xml`: schema id 4, version 3 (the ME journal stream)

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

The field is part of order schema 15. It is not written to the journal or the snapshot; the reason says what happened.

## Limit of resting orders

At most `commandLedgerCapacity` orders rest on all books together. The books of 64 markets can hold far more than a
member's heap, and a snapshot needs heap for each of them; this is the bound the heap figures below count with.

A create that would rest above the limit ends as at a full book: `REJECTED` with `BOOK_FULL` (4). Its sweep comes
first: one that trades and has something left has filled a maker, and rests in its place. Orders that never rest
(`IOC`, `FOK`, `MARKET`), cancels, amends and releases never meet the limit. The count is the number of resting orders in the
snapshot, so every member answers alike, restored or not. This starts with member generation **g8.0**.

| Series | What |
|---|---|
| `match_resting_orders` | orders resting on all books together |
| `match_resting_orders_limit` | the limit; alert at 80 % of it |
| `match_resting_orders_limit_rejects_total` | creates this limit turned away; a single full book answers the same but is not counted here. 0 at a start. Commands from before the start, which a member replays, are not counted, by their log time against the member's clock at its start |
| `match_fullest_book_side_orders`, `match_fullest_book_side_market` | orders resting on the fullest side of any book, and its `marketId` (0 while no order rests). A side is full at `match_engine_effective_book_capacity`. The two are read one after the other, so for one scrape they can name different markets |
| `match_heap_live_bytes`, `match_heap_max_bytes` | the member's heap in use after its last collection of any kind (-1 while none has run), and the most it can use |

## Behaviour switch

The recorded behaviour version decides the rules and the versions of every frame it sends and every journal record, never the
build. An `EngineConfig` with the recorded behaviour + 1 (and a higher `configVersion`) switches a running exchange to
it. `maxWireVersion` goes up the same way, by one per command. Neither ever goes down.

A step is accepted only when the leader of the current term runs a member level that has it. Under an older leader
every member refuses it and nobody stops. Under a newer leader, every member whose build does not have it stops with
exit 78 before it records anything. The log carries the leader's level only, so the engine cannot prevent this: before
you send a switch, a higher `maxWireVersion` or a genesis, ask every member for its build and send only when all of
them have the change. A member that stopped meets the entry again at every start; install the leader's build on it.
The first `EngineConfig` (the genesis) is judged by the same rule, and the leader's level counts as 0 before the first
term. This build (member level 1) has behaviours 2 and 3. Behaviour 3 lists up to 500 markets where behaviour 2 stops at 64;
nothing else differs, and the order schema and `maxWireVersion` stay at 15.

A behaviour is accepted only under a `maxWireVersion` that covers the order schema it writes. Raise `maxWireVersion`
first, or in the command that switches.

The schema version in a frame's header is judged by the recorded `maxWireVersion`. Before a genesis every build takes
15, the lowest order schema of this member generation, for every template. A sender stamps the version of the frames
it receives from the engine, and 15 until the first one; 15 is accepted in every state. It never stamps its own newest
version: frames above `maxWireVersion` are not applied, the command that raises it included. A behaviour or a schema
version is never dropped within a member generation.

This starts with member generation **g8.0** (order schema 15 only, snapshot layout 6) and requires a clean genesis.

## Adding a market

`AddMarket` (order schema 15, template 12, `ADMIN` sessions only) appends one market to a running engine. It names the
genesis, the recorded `configVersion` it was written against, and the row: id, symbol, price band and tick. The book
takes every other creation value from the recorded config. Nothing in an existing market changes, and there is no
command to change or remove a row.

- The same row again is a duplicate and changes nothing. Another `configVersion` than the recorded one is stale.
- A row is refused unless its id is the number of markets + 1 and above every recorded id, its symbol is free, it obeys
  the rules of a genesis row, and the engine holds fewer than 64 markets (500 from behaviour 3 on).
  `EngineConfigState.listingRefusal` is the exact rule.
- An accepted row raises `configVersion` by one and writes record 6 (`MarketAdded`) to the ME journal. The answer is
  visible in `config-status.json` and in the metrics: `match_add_market_*`, and `match_engine_effective_config_version`
  with `match_engine_effective_config_hash`, always of one config.
- The engine does not judge memory, because members would answer differently: a member whose heap cannot hold the market
  stops, and stops again at every start, because the entry stays in the log. The sender has to ask first, see below.

**Heap.** Every member shows on its metrics page what the sender needs. Send `AddMarket` (or `PrepareMarket`) only when
`match_listing_room_bytes >= cost` on every member:

- `match_listing_room_bytes`: max heap, minus the heap in use after the last collection and the markets built since,
  minus a reserve. 0 is no room, -1 is unknown (no config yet) and never means room. The reserve is what a snapshot of a
  full member and the order indexes take beside the books: 288 bytes for every order that the present books and one more
  can hold, at most `commandLedgerCapacity` orders, and 362 bytes for each of
  `commandLedgerCapacity`, because finished orders stay in the ledger until they are released. What the ledger has yet to
  allocate is added: nothing up to a capacity of 131,072, about 180 bytes for each entry above that (its slot and a range
  of released ids beside it).
  `HeapPlan.largestCapacity` turns the same figures around: the largest `commandLedgerCapacity` for a heap and its
  markets, with 15 % of the heap left free, for whoever writes a genesis. Give it the most markets the engine will ever
  have, not those of the genesis.
- `match_listing_cost_bytes`: both sides of the book, 40 bytes for each of `maxMatchesPerOrder`, and 16 KB for its market
  data.

**Ahead of time.** The service thread applies `AddMarket`, so every market of the member waits while the new one's memory
is allocated. `PrepareMarket` (template 13, the fields of `AddMarket`) lets each member allocate it before, on another
thread. It changes no replicated state and writes no record. `AddMarket` for exactly that row and `configVersion` takes
the prepared market, waits for one that is still being built, and builds its own in every other case; the result is the
same. A restarted member holds nothing prepared.

- `match_listing_prepared_market`: the prepared market's id; 0 none or being built; -1 the last build failed (no room,
  or out of memory) and the member goes on. `match_listing_prepared_hash` says which row it is (`PreparedMarketHash`),
  and `match_listing_prepare_attempts_total` counts the builds.
- A repeat for the row that is prepared or being built changes nothing, a repeat after a failure builds again, and
  another row replaces it. A prepared market counts as free room.
- Do not run a member with `-XX:+ExitOnOutOfMemoryError` or `-XX:+CrashOnOutOfMemoryError`: a failed preparation would
  then stop it.

An `EngineConfig` sent later must name every market, the added ones included.

## Market data stream

The leader sends the book and the last trade of every market to each `GATEWAY` and `FORWARDER` session, on a stream of its
own beside the session's cluster egress: Aeron stream id **1103** at the address of the session's response channel. There
is no other port, key or setting. An `ADMIN` session gets none, and a follower sends nothing.

| Template | Content |
|---|---|
| `BookSnapshot` 22 | the visible levels of one market |
| `BookDelta` 25 | what changed since `fromVersion` |
| `LastTrade` 30 | the newest trade of the market; trades in between are not sent |

- A reader subscribes to 1103 on the channel it gives as its egress channel, before it connects its session. With a fixed
  port the same `endpoint=<address>:<port>` on both is enough. With port 0 both subscriptions carry the same `tags=<n>`,
  and the reader takes `tags=` out of the resolved channel it puts in its connect request. The member uses the address of
  that channel and none of its other parameters. Frames can be fragmented: use a fragment assembler.
- Every frame starts with `leadershipTermId` and `meEpoch`. After a leader change two members can send for a moment: take
  the higher term and drop the lower one. A new term starts with a full book.
- Each reader has its own publication, so a slow one costs the others nothing. A frame it could not take is not sent
  again: its next frame of that market is a full book. A reader never gets a delta from a version it was not sent. It
  also gets a full book when it connects and every 10 s.
- A stream runs at most 256 KB ahead of its reader. A stream that ends (its session closed, the same address connected
  again, the leader stepped down) is revoked: what the reader's driver had not received is dropped. What it had received
  can still be read beside the next stream, so within one term a reader drops a book version or a trade id below the one
  it holds.
- One thread sends all markets. It looks for changes every 1 ms (every 0.1 ms with `TRANSPORT_IDLE_MODE=busy_spin`; it
  never spins, and looks every 20 ms while nobody listens or this member does not lead). The first change of a quiet
  market goes out at once, later ones at most every 20 ms per market, and what happens in between is seen as its result
  only. It asks for the books that changed and the matching thread copies them, one between two orders; the matching
  thread never waits for it.
- A fault here never stops matching. A market whose send fails is tried again every 20 ms while the others go on. When the
  thread itself fails it goes on after a pause (100 ms, doubling up to 5 s) and every reader gets full books. A reader has
  to treat a market as stale that it got no full book of for longer than 10 s and a margin: heartbeats and the frames of
  other markets say nothing about it.
- Nothing is sent before the genesis is recorded. From then on every listed market gets its full books, also one without
  any order. A market that no command has touched since it was listed has book version 0 and no levels; its first change
  comes as a full book, not as a delta. The version is in the snapshot and in the log, so a restart does not lower it, and
  within one term it only rises.
- A restarted member knows no last trade until the next one.
- The last trade comes before the book it changed, with a delta and with a full book. A reader that stops between the
  two holds a trade without its book for a moment, never a new book with the former trade.
- Each reader costs the leader's media driver one publication log of three 4 MB terms, 12.6 MB of `/dev/shm`, allocated
  when the stream opens, and the reader's own driver an image of the same size.
- A stream is opened only while the driver's directory has room for it and a reserve beside it, with the embedded driver
  and with an external one: three terms of the largest of `TRANSPORT_LOG_TERM_LENGTH`,
  `TRANSPORT_SNAPSHOT_TERM_LENGTH`, `TRANSPORT_TERM_LENGTH` and, with the journal, `TRANSPORT_JOURNAL_TERM_LENGTH`, plus
  16 MB (208 MB with the defaults). It is what the member needs for the next log of its own: a snapshot, the replay to a
  member that catches up, a journal reader, a new session. Without that room the member goes on without the stream. It
  logs one CRITICAL line, counts each look in `match_market_data_open_failures_total` and looks again after 1 s, then
  with a pause that doubles up to 60 s.

`match_market_data_frames_total` and `_bytes_total` count what was sent, `_failed_offers_total` what a reader did not take,
`_forced_snapshots_total` the full books that followed, `_open_failures_total` the streams that could not be opened,
`match_market_data_readers` and `_readers_connected` the open streams and those somebody receives.
`match_market_data_oldest_unsent_ms` is for how long the longest waiting market owes a connected reader a frame: normally
below 100, and the one to alarm on. `_flush_errors_total`, `_failing_markets` and `_publisher_restarts_total` say why, and
the log names the market.

## Package manifest

Each published package carries a `manifest.json` (contract 2) that states what the build speaks at run time:

- `provides`: the interface versions the jars serve, printed by
  `java -cp match-cluster.jar com.match.infrastructure.persistence.PackageInterfaces` from the code's own constants
  (order schema 15, ME journal schema 3, behaviour 3, config status format 1, and the rest).
  `cluster-consensus` is the rule by which the members of one cluster count an entry as committed: 2 is
  `com.openexchange:aeron-all` (Aeron 1.54.3 with a changed consensus module, see `aeron/` in cluster-kit), 1 or no
  number the official Aeron. Members of two numbers must never run in one cluster: stop all members before the first
  one starts with a build of another number. The build fails when the number and the Aeron in the jar do not agree.
- `requires`: the inclusive version range of each interface the jars read or replay, from `interfaces.json`
  (order schema 15..15, behaviour 2..3, Aeron protocol 1..1, worst price of a market order 1..1). A test holds each range to the decoder's floor and
  ceiling, or the supported behaviour versions, in the code.
- `settings`: the environment variables the member accepts under its `MATCH_` and `ME_` prefixes, from the same
  list its unknown-setting refusal uses.

## Build and test

Requirements: Linux, Java 21, Maven 3.9+.

The build depends on `com.openexchange:cluster-kit` at the version pinned in `pom.xml` (`cluster-kit.version`). It is resolved from GitHub Packages, which requires a token with `read:packages` even for public packages:

```bash
export GITHUB_ACTOR=<your-github-user>
export GITHUB_TOKEN=<token with read:packages>
./test-mvn -B -s .mvn-settings.xml clean verify
```

`./test-mvn` is Maven with a CPU set aside for the HTTP endpoint (`NODE_HTTP_CPU_SET`). The endpoint does not start without
one, so the tests that ask it fail under plain `mvn`.

For the five-minute PR suite use `make test MVN_FLAGS="-B -s .mvn-settings.xml"` or `make fast`. It reuses the JVM within each module and skips cluster and process tests plus the scenarios in `.github/ci/fast.excludes`. Use `make full` for all Maven tests with isolated JVMs. Beside it the `critical` job runs the tests of `.github/critical-tests.txt`, which says why each one is there. A push to main runs the same two jobs. The daily run, a manual run and a release tag require all shards. A red daily run opens an issue, and the next green one closes it. The daily or manual run on main also publishes `match-common` to GitHub Packages: start **CI → Run workflow** on `main` when a consumer cannot wait for the daily run, or before an Edge package of a commit that has none. Add `full-ci` before the next PR push to run them there too.

For local dependencies, install that exact cluster-kit version into `~/.m2` from a cluster-kit checkout, build `com.openexchange:aeron-all` there with its `aeron/build.py`, and build without `-s .mvn-settings.xml`.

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
MATCH_MAX_CLIENT_SESSIONS=18 \
BASE_DIR=/var/lib/match/node0 \
ME_AUTH_KEYS='<keyId>:<CLASS>:<secretHex>::users=*;...' \
ME_AUTH_CREDENTIAL='<keyId>:REPLICA:<secretHex>' \
java -jar match-cluster/target/match-cluster.jar
```

The jar manifest carries the required `Add-Opens`, so a plain `java -jar` works. Aeron needs a writable `/dev/shm` and raised socket buffers (`sudo make tune-persist`, see `deploy/tuning/system-tuning.sh`).

## Key configuration

All knobs are environment variables (most also accept a system property). The full reference is on the website: https://openexchange.dev/docs (Configuration).

| Variable | Default | Purpose |
|---|---|---|
| `CLUSTER_NODE` | none, required | Member id (a non-negative integer naming a host in `CLUSTER_ADDRESSES`). Missing or malformed refuses the boot (exit 78) |
| `CLUSTER_ADDRESSES` | none, required | Comma-separated member hosts, no empty entry (exit 78 otherwise) |
| `CLUSTER_TIME_UNIT` | none, required | The cluster time unit: exactly `us`, cluster time in microseconds of the epoch (`ms`, any other spelling or an unset value refuse the boot with exit 78). It selects the consensus module's clock; the engine binds the unit the log reports (the snapshot, or the first term event) and a mismatch halts the member (exit 1, `[CLUSTER-TIME] log unit X != configured Y`). Same value on every member. `-Daeron.cluster.clock` must not be set |
| `MATCH_MAX_CLIENT_SESSIONS` | none, required (deploy `18`) | How many client sessions the cluster holds at once (16..1024), the ones still connecting included; the leader refuses the next one. Every bridge, market data reader and operator tool holds one, and a process that died keeps its session for 10 s: count the processes and double it. Only a connect is judged: a member restores a snapshot with more open sessions and keeps them. The same value on every member. Missing or out of range refuses the boot (exit 78). The package manifest provides it as `client-session-limit: 1` |
| `CLUSTER_PORT_BASE` | none, required | Base port (1..65529); per-member offsets come from cluster-kit `ClusterPorts` (exit 78 otherwise) |
| `CLUSTER_PORT_STRIDE` | none, required | Ports between two members' blocks: `0` when each member has its own host (every host on the same ports), `100` when members share a host. Unset or malformed refuses the boot (exit 78) |
| `BASE_DIR` | none, required | Cluster data directory, an absolute path (exit 78 otherwise) |
| `METRICS_PORT` | computed: `CLUSTER_PORT_BASE + nodeId x CLUSTER_PORT_STRIDE + 6` | `/health`, `/ready`, Prometheus `/metrics`, `/state-check`: the same on every host at stride 0. Each answers only a GET of exactly its path with no query and no body (another method 405, a longer path 404, a query or a body 400). Optional; a value that disagrees with the computed port refuses the boot |
| `NODE_HTTP_CPU_SET` | none, required for the HTTP endpoint | the CPUs of `/health`, `/ready` and `/metrics` (a list such as `0-1`), on physical cores the engine does not run on (`CPU_SET` in the deploy files). Without it, or when a core is shared, the member runs, but nothing answers `/health`, `/ready` or `/metrics` |
| `TRANSPORT_CONSENSUS_TERM_LENGTH` | `1m` | The consensus channel's term. Without it the channel took the driver's term (16m): two publications and two images of 48 MB per member of three. A power of two in [64k, 1g]; anything else refuses the boot |
| `ME_AUTH_KEYS` | unset (every session rejected) | Node key table: `keyId:CLASS:secretHex::users=*` entries joined by `;`. Classes: `GATEWAY`, `FORWARDER`, `ADMIN`, `REPLICA`. A malformed table stops the node at boot. Environment only; a set `-Dmatch.auth.keys` property (any value) refuses the start (exit 78), since a property would put the secrets on the process command line |
| `ME_AUTH_CREDENTIAL` | none, required on a member and the bundle capture | Client credential `keyId:CLASS:secretHex`, class `REPLICA`, a key of `ME_AUTH_KEYS`. A member presents it to its peers' archives (log and snapshot replication, the boot's log-start read, the catch-up watchdog's and the follower retention floor's read of the leader's log start); the bundle capture (`BundleCaptureMain`) to the node's archive it replicates from (unset or another class: exit 78 before anything is opened). Unset, another class or not in the member's table refuses the boot (exit 78). It is read from the environment only: a set `-Dmatch.auth.credential` (any value) refuses the start, since a property would put the secret on the process command line |
| `MATCH_ENGINE_FROM_CONFIG` | unset | Removed: engines are created only from the replicated `EngineConfig` message. Any value refuses the boot as an unknown setting (exit 78). Unset it |
| `MATCH_ENGINE_IMPL`, `MATCH_ENGINE_BOOK_CAPACITY` | unset | Removed: the order book implementation and capacity come from the replicated `EngineConfig`. Set, either refuses the boot (exit 78) |
| `SETTLEMENT_JOURNAL_ENABLED` / `SETTLEMENT_JOURNAL_DIR` | `false` / none | Enables the ME journal; the directory must be on disk, not tmpfs |
| `SETTLEMENT_JOURNAL_READER_KEY_IDS` | none, required when the journal is enabled | Comma list of the `GATEWAY` key ids of `ME_AUTH_KEYS` that may read the ME journal archive: the settlement bridge's and the market data reader's keys. Any other `GATEWAY` key is rejected at connect. Unset, malformed, or naming a key that is not in `ME_AUTH_KEYS` or not of class `GATEWAY` refuses the boot (exit 78). A key listed here can replay every trade in the settlement journal, with the user ids and order ids of taker and maker: give one only to a process trusted with them. The market data reader holds one |
| `SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS` | none, required when the journal is enabled | Comma list of the ids of `SETTLEMENT_JOURNAL_READER_KEY_IDS` that the settlement bridges present. The archive runs at most 24 replays and keeps 8 for these keys: a replay request of another reader is refused once 16 are taken. Unset, malformed, naming a key twice or one that is not a reader's refuses the boot (exit 78) |
| `SETTLEMENT_JOURNAL_ARCHIVE_BIND` | `localhost` | Listen address of the ME journal archive (port base + id x stride + 10). Off-host readers need the member's own cluster address. A wildcard (`0.0.0.0`, `::`, `*`, set but empty) refuses the boot (exit 78), as does a wildcard member address in `CLUSTER_ADDRESSES`. The port must be reachable only from the settlement bridge and market data hosts |
| `SNAPSHOT_LOG_BYTES`, `SNAPSHOT_INTERVAL_MINUTES`, `SNAPSHOT_PRUNE_ENABLED` | see cluster-kit | Snapshot cadence and log pruning (shared with the core). With `SNAPSHOT_MODE=shadow` keep snapshots well over 10 s apart: a pair of images is known to every member only after about that long, and after three snapshots without a known pair the members write full snapshots (`snapshot_full_fallback` 1) until two pairs in a row are known again |
| `SNAPSHOT_MODE` | `off` | `off`: full snapshots; `shadow`: see "Snapshot mode" |
| `TRANSPORT_DRIVER_MODE` | `embedded` | `external` connects to a standalone media driver (the cluster-tools `aeronmd@.service`) |
| `TRANSPORT_IDLE_MODE` | `busy_spin` | `busy_spin` (dedicated cores), `backoff` (a shared host) or `sleep` (a small host, 1 ms sleeps). Every agent of the member follows it. Threads that spin with `busy_spin`, each needs a core: the consensus module, the service and the member archive (one thread, three with `TRANSPORT_DRIVER_THREADING=dedicated`), with the ME journal enabled also its writer and its archive, so 5 (7 dedicated). The media driver adds 1 (3 with dedicated threads), in its own process with `TRANSPORT_DRIVER_MODE=external`. One more core serves the member's other threads |
| `TRANSPORT_MTU`, `TRANSPORT_TERM_LENGTH` | see `TransportConfig` | Aeron transport tuning |
| `TRANSPORT_INTERFACE` | removed | No longer read: set at all, it refuses the boot with exit 78. A client session keeps the send address of the leader that opened it, so a member's own address there left the next leader unable to reach any client after a leader change. The host's routes choose the send address; on a host with several addresses a member still listens only on its `CLUSTER_ADDRESSES` entry |
| `TRANSPORT_DRIVER_CLIENT_LIVENESS_MS` | `5000` | Embedded mode: the driver's client liveness timeout (1000..600000), also the longest whole-process pause a node survives (after a longer stall the node exits 1 for a supervised restart). External mode: `aeron.client.liveness.timeout` in `deploy/media-driver/driver.properties` |
| `TRANSPORT_DRIVER_PUBLICATION_UNBLOCK_MS` | `10000` | Embedded mode: the driver's publication unblock timeout (2000..1200000); must exceed `TRANSPORT_DRIVER_CLIENT_LIVENESS_MS` or the node refuses to boot. External mode: `aeron.publication.unblock.timeout` |

Invalid values are refused at startup rather than silently defaulted.

The jar takes no argument: one refuses the boot with exit 78 (the arguments are not printed). A `MATCH_*` or `ME_*` environment variable or `match.*` system property the jar does not read (a misspelt name, another process's setting) refuses the boot with exit 78, one line naming every such name and the names the jar reads, never a value. The list is `match-cluster/src/main/java/com/match/MatchSettingNames.java`; `match-launch` unsets its own `MATCH_JAR` before the JVM starts. A process manager that passes its whole environment to the engine must leave its own `MATCH_*` and `ME_*` names out.

### Process lifecycle

The node's lifecycle is cluster-kit's `EngineLifecycle.installMember`, the first thing the process does. Every setting it reads is required, with no default: unset, malformed or out of range refuses the boot with exit 78 and one line, `[LIFECYCLE] REFUSED <reason>`, before anything is registered or written. That covers the settings below, `CLUSTER_PORT_STRIDE`, the rejoin, leader-elect and catch-up settings and the retention floor's settings under "Log retention and catch-up". The deploy value is what `deploy/env/cluster.env.example` sets.

| Variable | Default | Purpose |
|---|---|---|
| `ENGINE_SHUTDOWN_TIMEOUT_MS` | none, required (deploy `4000`) | bound on the close after SIGTERM. A member that waits for a stuck settlement journal does not close within 4 s and ends at this bound; nothing is lost, its restart writes the missing records again |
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

At level 0 a member whose host restarted cuts its log at the first lost write, rejoins and catches up, and stays flagged until an operator acknowledges the possible loss with `java -cp <jar> com.openexchange.cluster.ArchiveLossAck <archiveDir> --operator <name> --note <text>`: while `oe-host-restart-loss.pending` exists, `/metrics` carries `match_archive_host_restart_loss_unacked{archive="match"} 1` and `/health` an `archive_host_restart_loss:` text; readiness is unchanged. A cut of the settlement journal after a host restart is refused (`HOST_RESTART_CUT_UNSUPPORTED_KIND`, reseed the member and set its journal folder aside). `/metrics` also carries this boot's counts, labelled `archive` (`match`, `match-journal`) and `kind`: `match_archive_tail_repairs_total`, `_tail_stop_set_total`, `_host_restart_verifications_total`, `_host_restart_cuts_total`, `_host_restart_cut_bytes_total`, and the gauge `match_archive_host_restart_cut_position{archive,recording}`. Every repair is recorded in `oe-tail-repairs.log` in the archive directory.

### Archive access

Both archives a member launches authenticate every control session and authorise every request; Aeron's default
would let any host that reaches a control port purge, truncate, detach, delete or migrate recordings.

| Archive | Port (offset) | Owner (any request) | Remote readers | Other sessions |
|---|---|---|---|---|
| member cluster archive | +1 | the member's own clients (consensus module, service container, snapshot check, log pruner, catch-up watchdog) | `REPLICA` key of `ME_AUTH_KEYS`: a peer member's archive replicating log or snapshots, a peer's catch-up watchdog and follower retention floor reading the leader's log start, the bundle capture | rejected, a session with no credential included |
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
limit; Aeron's replication sends `StopReplay` without waiting for the answer, so its refusal changes
nothing for it. Any other credential, class or secret is rejected at connect.

Remote readers send a six-byte hello containing the protocol version, class and key ID. They answer a fresh
Archive challenge with HMAC-SHA256. Archive sessions, cluster sessions and a cluster backup's consensus
queries use separate proof domains: a proof for one never answers another, and no secret is sent.
Deploy members, archive clients and bundle tools together. Older static Archive credentials are rejected.
Rotate the keys when upgrading. Archive traffic remains unencrypted: keep it on the private network.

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

An error can also come back with other numbers in its text each time, or with other errors in between. Such errors count
by kind: the type and the message without the numbers, and the place that raised it. A kind that comes at least 200
times within 30 seconds, and all through them, is a loop: the member logs one `CRITICAL` line that names the kind,
`match_aeron_error_loop` is 1, and the detail line of `/health` and `/ready` has `aeron-error-loop:` with the type and the
count. This lasts until fewer than 100 are left in the last 30 seconds. A member that was not ready at any time in the
30 seconds ends with exit 2, as after 200 consecutive identical errors; a ready one stays up.

Aeron also keeps each distinct error in a buffer of its own in the mark files, 1 MB each, and prints an error with its
stack trace once that buffer is full. The member turns this printing off (`aeron.fallback.logger=no_op`, whatever the
start sets): its log has every error of the member itself. The buffers can fill with what clients sent, so read the
log and `match_aeron_errors_total`, not the buffers.

A member never runs on without one of its agents (archive, consensus module, service container, media driver, journal
writer). A Java `Error` in one of them, an `OutOfMemoryError` for example, halts the process at once with exit 4 and one line
naming the agent and the error; nothing is closed first. An agent whose thread ends for any other reason is a fatal
fault (exit 1). The deploy units restart both.

Nor does it run on with a settlement journal that is stuck. The service thread writes every record into a ring in memory
and waits when the ring is full; it never drops one. While the journal writer takes records, however slowly, it waits as
long as needed. When the ring is full and the writer has taken nothing for 30 seconds the member exits 1 with
`SETTLEMENT JOURNAL STUCK` in its last lines: a blocked leader keeps its heartbeats, so without this no other member would
take over. The restart writes the missing records again from the log. If the cause is still there (a full disk), it exits
again after the same time, and the units' backoff bounds the rate.

A snapshot waits for the settlement journal. A restart replays the log from the newest snapshot on, so a journal record
from before it that is not in the archive could never be written again. A member therefore starts writing a snapshot only
once its journal archive has recorded every record from before it; the wait shows in
`match_snapshot_last_journal_wait_seconds` and `match_snapshot_max_journal_wait_seconds`. When the archive has recorded nothing
for 30 seconds the member exits 1 with `SETTLEMENT JOURNAL STUCK AT A SNAPSHOT`, and at once with `INCOMPLETE AT A SNAPSHOT` when
a record can no longer reach the archive. It has no snapshot at that position then; the restart replays from the one
before and writes the records again. This holds for the snapshot of a cluster shutdown too: that member stops with exit 1
instead of 0.

`match_settlement_journal_recording_stalled_seconds` names how long records have waited while the journal archive
recorded nothing, from the first record on, and is 0 while none waits: alarm on it at 5 seconds, on every member. It
rises long before the ring is full or a snapshot comes. When it rises on every member, on full disks for example, act
before the next snapshot: all members would stop at it.

The journal archive and the member archive are separate folders, and a journal belongs to the state it was written from.
Both archive folders therefore hold a file `match-journal-pair` with the member's number and one id. A member whose journal
holds records exits 78 with `SETTLEMENT JOURNAL REFUSED` before anything is launched when a file is missing or damaged, or
names another member or another id. **A reseed or a restore of a member replaces `<BASE_DIR>/cluster` and
`<BASE_DIR>/archive` and must set its journal folder aside**: rename `<SETTLEMENT_JOURNAL_DIR>/node<N>`, do not delete it, it
can hold the only copy of a record. The member then journals into a new folder, from its snapshot on. A journal without a
single record is always accepted, and the member writes a new id into both folders. A tool that prepares a member with a
journal calls `JournalPairing.write`. What the files cannot tell: a member whose own older copy of the archive is put
back beside its journal, because that copy has the same id.

Every settlement journal recording says where it starts, from the moment it exists and while it is still empty. Its channel
carries the alias `mej.v1.s<start>.g<genesisId>`: the number of its first record, and the genesis the member knew then (0
before the genesis). A restarted member opens a new recording once its snapshot is loaded, from the number after the
snapshot's last; its older recordings answer only for the numbers below that. Retention moves a recording's start position,
never its name: the name says which numbers a recording answers for, the start position which of them are still there. If the
first record has another number, the member writes nothing and exits 1 with `SETTLEMENT JOURNAL NUMBER MISMATCH`.
`TRANSPORT_JOURNAL_TERM_LENGTH` is the only part of that channel an operator sets.

Nor does it run on with an archive that no longer records the cluster log. A leader commits nothing that its own archive
has not recorded, and keeps its heartbeats, so with a write that never returns the exchange would stand still behind it.
A follower in that state holds nobody: the log does not wait for its slowest follower (maximum flow control, in both
driver modes). But once its receiver window for the log is full (`TRANSPORT_LOG_RCV_WINDOW`) it loses the log, and it cannot
join again while the recording does not end. A member on which log data waits while its archive records nothing therefore
exits 1 with `CLUSTER LOG RECORDING STUCK`, also after it lost the log, and its restart catches up.

The limit is 30 seconds, and 10 seconds for a follower the others can do without: the leader has committed more than
this follower has recorded. The leader, the member of a single-member cluster and a follower whose record the quorum
needs keep the 30 seconds: the exit of the first costs an election, that of the others frees nobody. So does a member
that has not been level with the leader since its start, so that a slow catch-up is not started over. When a
leader ends, the exchange goes on after the election; client sessions end after 10 seconds without the exchange, so
clients may have to connect again. When both followers are stuck, on one slow
disk, nothing is committed whether they run or not; they exit, and the exchange goes on when one of them is back.

An idle cluster, a slow disk that still writes and a member that catches up never trigger it. A pause longer than the
limit does, whatever its reason; the member is back after its restart. `match_cluster_log_recording_stalled_seconds`
names the time already waited and is 0 while the archive records or nothing waits: alarm on it at 5 seconds, on every
member. `/health` and `/ready` do not change before the exit. Time in which the member could not look at the recording
counts in the metric, never to the exit.

### Snapshot mode

By default (`SNAPSHOT_MODE` unset or `off`) a snapshot is the full state, written by every member at the same log position; the exchange waits for it. With `SNAPSHOT_MODE=shadow` a snapshot is a small stub that says where the state stands. The leader writes only the stub and goes on. Each follower writes the full image into its own archive beside it, then fetches the other follower's and compares: two equal images verify that position, and a member frees its log only behind a verified one. The leader holds no image; it frees its log when both followers say that they hold the pair.

- **Restart.** A member that finds a stub restores from the image at that position, from a newer one (it then skips the log entries the image already holds; only when its settlement journal on disk has every record of them), or from an older one and the log after it. With no usable image of its own it fetches one from another member. If nothing fits, it stops with a line that says why; it never starts empty.
- **A follower is missing.** Nothing can be compared, so no log is freed at first. After three snapshots without a pair the members write full snapshots again, with a CRITICAL line that names the member to check, and return to stubs once pairs verify again. `snapshot_full_fallback` is 1 meanwhile; alarm on `shadow_snapshots_without_pair` at 3 or more.
- **After a start from a full snapshot** (the first start with `SNAPSHOT_MODE=shadow`, or a restart while a follower was missing) a member writes full snapshots until two in a row have a pair, because the log below the one it started from may be gone. This is normal: `snapshot_full_fallback` is 1 and one notice line says so. If three snapshots pass without a pair, the CRITICAL lines begin.
- **Two images of one position differ.** The log is kept until an operator decides, and no full snapshot moves past it.
- **Back to `off`.** A member still on a stub restores from its images; its next snapshot is a full one.

Refused at boot with exit 78 in shadow mode: fewer than three members, `SNAPSHOT_PRUNE_ENABLED=false`, and any of the values below that would leave a log unprotected or never freed.

| Variable | Default | In shadow mode |
|---|---|---|
| `SNAPSHOT_MODE` | `off` | `shadow` |
| `SHADOW_PRODUCER` | `designated-follower` | must be `every-follower` |
| `SHADOW_LEADER_REMOTE_HOLDERS` | `1` | must be at least `2` and at most the number of the other members |
| `SHADOW_PULL_SOURCES` | empty | the archive endpoints (`host:port`) of the other members, all of them, as in the members table |
| `SHADOW_PRODUCER_BUFFER_MB` | `512` | the buffer an image is written into (1..2047); a larger image is not written, and counted |

The other `SHADOW_*` settings keep their defaults; cluster-kit's `docs/shadow.md` lists them. While a follower writes its image it applies no log, and what the leader sends meanwhile has to fit into the log's receive window (`TRANSPORT_LOG_RCV_WINDOW`, below). The leader does not wait: with a full window the follower loses the log and catches up from the leader's archive. Each follower takes its image at every snapshot while it would fill at most 90 % of that window at the recent rate; above that it skips the image, and the skip is counted (`shadow_producer_deferred_window_total`). `SHADOW_PRODUCER_WINDOW_BUDGET_PCT` and `shadow_producer_overdue_fitting_taken_total` belong to `designated-follower` and have no effect here. `shadow_producer_fallback_missing` must be 0: with 1 nothing bounds the log while pairs are missing.

### State check

`GET /state-check` on a member's node endpoint (`METRICS_PORT`) answers whether the running members hold the same state: each member that was asked computes the digest of its own state at its next snapshot. It needs `SNAPSHOT_MODE=shadow`; on full snapshots the answer is `not_known` with the reason `not_shadow_mode`.

1. Write the request on every member's host as `<cluster dir>/state-check/request.tmp` and rename it to `request`. The six lines, their ranges and every reason are in cluster-kit's `docs/shadow.md` ("The state check on request"). Use a new `id` each time.
2. Wait until every member answers this `id` with `armed`, then take one snapshot.
3. Read `measured` on every member. Equal `digest` at one `position`, with equal `build` and `layout`, is equal state. It is the number that `match_snapshot_image_digest` shows for an image of that position, on a member that compared two of them. Compare the text; a float loses digits.

Followers write their image at every snapshot in this mode, so `write` stays `false`. The service thread of a member that writes no image at that snapshot, the leader included, stands still for one encoding of the state (`encodeMs` in the answer); a request whose estimated pause is above its `max_pause_ms` is refused with `pause_too_long`. The digest is computed on the image writer's thread. A request never enters the log, and without one a member does nothing more at a snapshot. A restart, a new leader or term, or the end of its time ends a request: the answer is then `not_known`, never a digest.

### The cluster log's window

| Variable | Default | Purpose |
|---|---|---|
| `TRANSPORT_LOG_TERM_LENGTH` | `64m` | term length of the log channel |
| `TRANSPORT_LOG_RCV_WINDOW` | the smaller of `16m` and half the term | how much log a follower that stands still can take; beyond it the follower loses the log and catches up, the leader does not wait (64k to half the term) |
| `TRANSPORT_LOG_SO_RCVBUF`, `TRANSPORT_LOG_SO_SNDBUF` | `16m` | socket buffers of the log channel (64k to 1g); the receive buffer is at least the window |

They apply in every snapshot mode, under both driver modes, and to the log channel only. The kernel cuts a socket buffer to `net.core.rmem_max` or `net.core.wmem_max` without an error, so the node asks it at boot and exits 1 with the name of the sysctl when it grants less: set both to at least 16777216 (`deploy/tuning/system-tuning.sh` does). The window takes no shared memory; a longer term does, three times its length for each log buffer.

### Log retention and catch-up

The pruner and the cluster watchdogs come from cluster-kit; the engine arms them on every node in both driver modes, with no setting of its own. Every setting below is required (no default): unset, malformed or out of range refuses the boot with exit 78 (see "Process lifecycle"). The retention floor applies when `SNAPSHOT_PRUNE_ENABLED` is on (the default). Details in cluster-kit's README ("Log retention and a member that was away", "Rejoin and peer reachability").

| Variable | Default | Purpose |
|---|---|---|
| `RETENTION_FLOOR` | none, required (deploy `apply`) | `apply`: a member never purges log that another member may still need (the leader holds its purge at the lowest member position, a follower at the leader's log start). `report` only logs the floor |
| `RETENTION_MEMBER_WAIT_MS` | none, required (deploy `1800000`) | how long the floor waits for a member that does not move before the purge goes on without it (1000..604800000) |
| `RETENTION_MEMBER_WAIT_BYTES` | none, required (deploy `2147483648`) | how far behind the newest snapshot a member may fall before the floor stops waiting for it (1048576..1099511627776) |
| `RETENTION_PROBE_TIMEOUT_MS` | none, required (deploy `5000`) | bound on one read of the leader's log start from the leader's archive (100..60000) |
| `RETENTION_RECHECK_MAX_MS` | none, required (deploy `60000`) | longest wait between re-checks of a retention floor that stopped the last purge pass; a floor that rose is purged behind at once, without a new snapshot (1000..3600000) |
| `RETENTION_OFFBOX` | none, required (deploy `off`) | `required`: the purge never passes this member's off-box watermark (the position up to which the log is durably stored off the cluster's hosts), and a watermark that is missing, invalid, from another cluster or above the commit position holds the whole log until a correct one is set or an operator releases it; in every case for at most `RETENTION_OFFBOX_MAX_HOLD_BYTES`. `report`: evaluated, logged and exported, not applied. `off` with a watermark file present refuses the start |
| `RETENTION_OFFBOX_ALARM_BYTES` | none, required (deploy `2147483648`) | log bytes held for the off-box copy above which every purge pass prints a CRITICAL line; an alarm, not a limit (1048576..1099511627776) |
| `RETENTION_OFFBOX_STALE_MS` | none, required (deploy `3600000`) | age of the watermark file above which every purge pass prints a CRITICAL line; it does not change the floor (1000..604800000) |
| `RETENTION_OFFBOX_MAX_HOLD_BYTES` | none, required under `RETENTION_OFFBOX=required` (deploy `4294967296`) | the most log, in bytes behind the commit position, held for the off-box copy, for the log and the settlement journal; past it the purge goes on and the log without a copy is recorded as a gap (65536..1099511627776, at least one archive segment) |
| `ENGINE_CATCHUP_REFUSALS` | none, required (deploy `3`) | failed catch-up attempts in a row after which a member reads the leader's log start; a member below it exits 1 (1..1000) |
| `ENGINE_CATCHUP_REFUSAL_WAIT_MS` | none, required (deploy `30000`) | the time bound next to the count: catch-up failing this long triggers the same check (1000..3600000) |
| `ENGINE_REJOIN_PEER_WINDOW_MS` | none, required (deploy `10000`) | how long a gap in the evidence of a reachable quorum is bridged before the rejoin watchdog's clock is cleared (1000..600000); keep it at or above the driver's publication connection timeout. It must be larger than the leader heartbeat timeout (1000), or the boot refuses with exit 78. `ENGINE_REJOIN_WAIT_MS` must exceed it or the boot refuses |
| `ENGINE_LEADER_ELECT_WAIT_MS` | none, required (deploy `300000`) | how long a leader elect may stay in LEADER_LOG_REPLICATION or LEADER_READY (Aeron gives these no timeout) while a quorum of members is reachable before it exits 1 for a supervised restart (10000..3600000); must exceed `ENGINE_REJOIN_PEER_WINDOW_MS` |
| `ENGINE_REJOIN_PROBE_TERM_LENGTH` | none, required (deploy `65536`) | term length in bytes of the rejoin watchdog's idle peer probe publications, opened sparse on their own term instead of the consensus channel's (a power of two, 65536..1073741824) |
| `ENGINE_REJOIN_PROBE_STREAM_ID` | none, required (deploy `4306`) | stream id of the rejoin watchdog's participation subscription on each member's own consensus endpoint, opened once the consensus module runs; the peer probes publish to it, so a member still loading its snapshot reads unreachable to its peers (1..2147483647, must differ from the consensus stream id; use the same value on every member) |

#### A copy off the cluster's hosts (`RETENTION_OFFBOX`)

With `RETENTION_OFFBOX=required` a member purges to the lowest of its own floor, the retention floor and its off-box watermark: the position, in bytes of the cluster log, up to which the log is durably stored off every host of the cluster. The watermark is a file on the member (`<clusterDir>/retention/offbox-watermark`) written by a command run on that member's host; this jar carries it:

```
java -cp match-cluster.jar com.openexchange.cluster.OffBoxWatermarkTool set --cluster-dir <dir> --engine match --cluster-id <n> --genesis-id <g> --log-position-bytes <p> --source <name>
```

`release`, `show` and `clear` are the other commands; the file format, the states and the exit codes are in the cluster-kit README. A lost, invalid or foreign watermark, or one above the member's commit position, holds the log until a correct `set`, an operator's `release`, or the limit `RETENTION_OFFBOX_MAX_HOLD_BYTES`: an unreachable store costs history off the hosts, never a disk. Log purged without a copy is a gap, recorded in `<clusterDir>/retention/offbox-gaps` (`OffBoxWatermarkTool gaps --cluster-dir <dir>`). `/ready` stays 200 while a member holds; `/health` names the hold and an open gap after `log-pruner:`, as it does a pruner that ended. A purge pass prints a CRITICAL line, and the gauges are `match_retention_offbox_max_hold_bytes`, `match_retention_offbox_behind_bytes`, `match_retention_offbox_gaps`, `match_retention_offbox_gap_open`, `match_retention_log_bytes`, `match_retention_pruner_wake_age_ms`, `match_retention_offbox_mode`, `match_retention_offbox_state`, `match_retention_offbox_position_bytes`, `match_retention_offbox_held_bytes`, `match_retention_offbox_age_ms` and `match_retention_offbox_released_bytes`. The file must carry `engine=match`, the member's cluster id and the `genesisId` of its recorded `EngineConfig` (the ME epoch). A cluster before its genesis records no genesis id, so under `required` it is unbound and holds its log until the genesis `EngineConfig` is recorded.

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

`match_command_ledger_tombstone_ranges` and `match_command_ledger_floors` are the released order ids the durable command ledger keeps, as merged ranges and as per-order floors. Each member reports its own; every snapshot carries them, so a count that keeps rising makes snapshots larger. A floor is there for each order that the core holds live and whose create it has released; it goes with the core's `ORDER` release when that order ends. So the floors follow the live orders and do not grow over months. Nothing in the engine enforces that: a count far above `match_resting_orders` means orders that the core never releases.

What a line a member writes starts with depends on where it goes. In the systemd journal it is the priority, `<4>[SNAPSHOT] ...`, which systemd takes off and stores: 2 for `CRITICAL` and `FATAL`, 3 for `ERROR`, 4 for `WARN` and `WARNING`, 6 for `INFO` and for a line without a level, 7 for `DEBUG`. The time is not written, the journal has it, and a level word that only repeats the priority is left out; `CRITICAL` and `FATAL` stay. A line of a stack trace has the priority of the line above it. `journalctl -p warning` shows the warnings and everything above them. Anywhere else (a terminal, a file, a container's log) a line starts with its time in ISO-8601 UTC with milliseconds: `2026-11-27T11:44:31.654Z [INFO ] AeronCluster - ...` from the logger, `2026-11-27T11:44:31.654Z [SNAPSHOT] ...` for the tagged lines. There the frames of a stack trace and its `Caused by:` lines carry none and belong to the line above them; the head line of a printed trace has its time, and the text after the time is unchanged.

### Refused and unreadable input

Each member counts what it refused, on `/metrics`. A replicated refusal reads the same on every member that applied the same log; a counter starts at zero with the process.

| Series | What rises it |
|---|---|
| `match_ingress_unauthorized_total` | a frame the session's key class may not send: no mutation, journal or answer |
| `match_ingress_schema_rejects_total` | a frame of another schema id or version |
| `match_ingress_decode_rejects_total` | a frame with invalid bounds, or a body that does not decode (an unknown enum value included) |
| `match_ingress_unknown_template_drops_total` | a frame of a template this build does not serve |
| `match_ingress_above_ceiling_invalid_total`, `match_ingress_above_ceiling_drops_total` | a frame above the recorded wire version: a durable order command is journaled INVALID, any other frame is dropped |
| `match_preconfig_order_rejects_total` | an order command or a release before the genesis |
| `match_engine_unconfigured_refusals_total` | an engine entry point reached before the genesis behind that check; should stay 0 |
| `match_engine_config_rejects_total`, `match_engine_config_genesis_non_virgin_refusals_total` | an `EngineConfig` the decision table refused; a genesis for an engine that already holds state |
| `match_add_market_rejects_total` | an `AddMarket` refused: no genesis, another genesis, or a row that may not be listed |
| `match_overflow_rejects_total`, `match_invalid_qty_rejects_total` | an order whose values overflow the fixed-point range; an order without a positive quantity |
| `match_durable_invalid_kind_bits_total`, `match_durable_invalid_owner_id_total`, `match_durable_invalid_sign_total` | a durable command whose id does not match its kind, its order, or is negative; journaled INVALID |
| `match_durable_invalid_tif_total`, `match_durable_invalid_amend_reference_total`, `match_durable_invalid_amend_type_total`, `match_durable_invalid_market_price_total` | a time in force outside the allowed ones, an amend without the remaining quantity it expects, an amend to a market order, a market order without a worst price; journaled INVALID |
| `match_durable_invalid_execute_before_total` | a negative time limit, or a time limit on anything but an immediate create; journaled INVALID |
| `match_too_late_total` | an immediate create applied after its time limit; journaled REJECTED with reason 19 |
| `match_resting_orders_limit_rejects_total` | a create that could not rest because all books together hold as many orders as they may |
| `match_order_match_limit_total` | an order or an amend ended at the most matches one order may make (`maxMatchesPerOrder`); the rest is cancelled with `MATCH_LIMIT`. No log line |
| `match_amend_remaining_mismatch_total` | an amend whose order has more left than the amend expected |
| `match_durable_capacity_total`, `match_durable_released_total` | a new command while the ledger is full; a command whose id was already released |
| `match_release_leg_live_total` | the release of an order that still rests in the book |
| `match_auth_sessions_rejected_total`, `match_backup_queries_denied_total` | a login with no key or a wrong one; a backup query from a class other than `REPLICA` |
| `match_archive_refused_requests_total`, `match_malformed_client_frames_total`, `match_driver_refused_channels_total` | see "Archive access" |

`match_ingress_apply_errors_total` and `match_aeron_errors_total` are faults, not refusals: the first ends the process, and neither should move.

## Load testing

Orders reach the engine only as the core's durable commands, so load is driven through the core: the order load generator `core-loadgen` in [openexch/core](https://github.com/openexch/core).

## Further reading in this repo

- `docs/settlement-journal-semantics.md`: when the journal emits a terminal for an amend
- `docs/ingress-apply-failures.md`: decode failures versus application faults

## Contributing and security

See [CONTRIBUTING.md](CONTRIBUTING.md). Report vulnerabilities privately as described in the [security policy](https://github.com/openexch/.github/blob/main/SECURITY.md).

## License

[Apache License 2.0](LICENSE).
