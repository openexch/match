# Deploying the matching engine

Units, a launcher and an image definition for running matching engine cluster members on hosts you manage. One member per host; the unit files are the same on every host, and the host's identity is one env file.

| Path | What |
|---|---|
| `systemd/match-member.service` | a member with the external media driver (production) |
| `systemd/match-member-embedded.service` | a member with the driver inside the JVM (development and demo) |
| `bin/match-launch` | the command every unit and the image run: checks the driver mode and the knobs it owns, then execs the JVM |
| `env/*.env.example` | the env files, one per scope |
| `oci/Dockerfile`, `oci/smoke.sh` | the image (published jar + Java 21, non-root, read-only root) and its smoke test |
| `render-verify.sh` | renders a 3-member cluster and checks the result |
| `media-driver/driver.properties` | the external driver's properties: cluster-tools publishes a byte copy of this file (pinned by commit and sha256) as the `driver.properties` its `aeronmd@.service` loads |
| `tuning/` | host tuning (the socket buffers `driver.properties` needs, isolated cores) |

The external media driver unit, `aeronmd@.service`, ships with cluster-tools (`deploy/systemd`).

The member's media driver (`aeronmd@match.service`, directory `/dev/shm/aeron-openexchange-match`) is the member's
alone: the archives' owner credential crosses its control streams, and any client of the same driver can read it there.
No other unit, tool or process attaches to that directory; a process that needs Aeron on the host runs its own driver.
There is one exception: a settlement bridge (`ct-bridge`) on the member's host that reads the journal over IPC has a
second client on this driver (`BRIDGE_ME_LOCAL_AERON_DIR` in its env file, off by default). A bridge that is taken over can
then read the owner credential and purge, truncate or delete the archives of this one member. The archives of the other
members are out of its reach. Without that setting the bridge reads over UDP on its own driver. The units run as one user,
so the directory's permissions do not keep another unit of the same host out: the rule is checked in the deploy files, not
enforced by the system.
`render-verify.sh` fails a render in which another unit or env file names it (see the main README, "Archive access").

## Install on a member host

1. Create the user both the engine and its driver run as: `useradd --system --no-create-home --shell /usr/sbin/nologin openexchange`.
2. Put the published `match-cluster.jar` at `/opt/openexchange/match/match-cluster.jar` and `bin/match-launch` at
   `/opt/openexchange/match/bin/match-launch` (mode 0755). Install Java 21 (`java` on the unit's PATH, or set `JAVA`).
3. Copy the units to `/etc/systemd/system/`. For the external driver, install the cluster-tools set at
   `/opt/openexchange/cluster-tools/` and its `aeronmd@.service`.
4. Write the env files under `/etc/openexchange/match/`:

   | File | Scope | Holds |
   |---|---|---|
   | `cluster.env` | the same on every host | `CLUSTER_ADDRESSES`, `CLUSTER_PORT_BASE`, `CLUSTER_PORT_STRIDE`, the lifecycle and retention bounds (required, no default), the ME journal and transport settings |
   | `member.env` | this host | `CLUSTER_NODE`, `SETTLEMENT_JOURNAL_ARCHIVE_BIND` (this member's own address in `CLUSTER_ADDRESSES`), and `METRICS_PORT` only as an optional override |
   | `host.env` | this host | `JAVA_HEAP`, `CPU_SET`, `NODE_HTTP_CPU_SET`, `JAVA_OPTS` |
   | `secrets.env` | root:root 0600 | `ME_AUTH_KEYS` and `ME_AUTH_CREDENTIAL` (this member's `REPLICA` key; systemd reads the file before dropping privileges) |

5. `systemctl enable --now match-member.service` (or `match-member-embedded.service`; the two conflict).
   Enabling the external unit also links it into `aeronmd@match.service.wants/`.

The cluster state lives in `/var/lib/openexchange/match/cluster` (`BASE_DIR`), the ME journal in
`/var/lib/openexchange/match/journal` (`SETTLEMENT_JOURNAL_DIR`); both are unit defaults an env file can move.

## Ports

`port = CLUSTER_PORT_BASE + id * CLUSTER_PORT_STRIDE + offset`: offsets 1 to 5 are UDP (archive control, client,
member, log, transfer), offset 6 is the node HTTP endpoint (`/health`, `/ready`, `/metrics`, `/state-check`), offset 10 (UDP) the
ME journal archive control. With stride 0 (one member per host) every host uses the same ports: 9001 to 9006 and
9010 at the default base. The engine computes the node endpoint port from the rule; `METRICS_PORT` is an optional
explicit override, accepted only when it equals the rule's number (any other value refuses the boot).

Both archive control ports authenticate every session (root README, "Archive access"), and the firewall still narrows
who reaches them:

- offset 10, the ME journal archive, listens on `SETTLEMENT_JOURNAL_ARCHIVE_BIND`, the member's own cluster address
  (a wildcard refuses the boot with exit 78). Open it only to the settlement bridge and market data hosts; they present
  the `GATEWAY` keys that `SETTLEMENT_JOURNAL_READER_KEY_IDS` (cluster.env) names, and any other key is
  rejected. A key named there can replay every trade of the journal, with the user ids and order ids of taker and
  maker: give one only to a process trusted with them. The market data reader holds one.
  `SETTLEMENT_JOURNAL_BRIDGE_KEY_IDS` names the bridges' among them: replay slots are kept for those.
- offset 1, the member's cluster archive, listens on the member's cluster address. Open it only to the other members;
  they present a `REPLICA` key.

## Network and trust

The cluster network and every host with access to the cluster's ingress are trusted. Aeron traffic is neither
encrypted nor signed per message, by design, for latency. Login to the cluster is authenticated
([trust model](https://github.com/openexch/cluster-kit/blob/main/docs/auth.md#trust-model)). Run the members on a private network:
they never face users, only the [gateway](https://github.com/openexch/gateway/blob/main/deploy/README.md#network-and-trust) does.

Who must reach each port (offsets as above):

| Port on a member | Reached by |
|---|---|
| +1 UDP, member archive | the other members, the bundle capture |
| +2 UDP, ingress | cluster clients: `ct-forwarder`, `oe-marketdata`, `ct-genesis` and other admin tools |
| +3 UDP, consensus | the other members |
| +4 and +5 UDP, log and catch-up | the other members |
| +6 TCP, `/health`, `/ready`, `/metrics`, `/state-check` (no credential) | monitoring, `oe-stream` (engine status), `ct-genesis` |
| +10 UDP, ME journal archive | the hosts of `ct-bridge`, `oe-marketdata` and `ct-journal-tail` |

Traffic also flows back over UDP, often to driver-assigned ports: members must reach each other and the
response and replay addresses of their clients and archive readers.

## Driver modes and restarts

- External: the member unit `BindsTo=` and is ordered `After=` its driver, `aeronmd@match.service`, which turns active
  only once its `cnc.dat` exists. When the driver stops or dies, systemd stops the member; when systemd restarts the
  driver, the member comes back with it (the member is `WantedBy=` its driver). Stopping only the member keeps it
  stopped. Stopping the driver stops both.
- Embedded: the driver runs inside the JVM; no driver unit.
- `match-launch` sets `TRANSPORT_DRIVER_MODE` from the unit and refuses an env file that says otherwise.
- `Restart=on-failure` with a backoff from 2 s to 60 s; exit 78 (a refused setting, or a member version this build
  cannot run with in the member's own state) is not restarted, 0 and 143 (SIGTERM) are a clean stop. Every other
  status is restarted: 1 (a fatal fault, another member that sent an incompatible version, or a cluster termination;
  stop the unit to keep a member down), 2 (the same error over and over), 3 (a decided restart) and 4 (an error such as
  out of memory in one of the member's agents).

## Memory and CPU

`JAVA_HEAP` (required), `CPU_SET` (taskset list), `NODE_HTTP_CPU_SET` and `JAVA_OPTS` are env knobs in `host.env`.
`NODE_HTTP_CPU_SET` names the CPUs of the HTTP endpoint. It must lie on physical cores outside `CPU_SET`, inside the CPUs
the unit or container may use, and `/usr/bin/taskset` must be installed. Unset, or sharing a core with the engine
(always the case when `CPU_SET` is empty), the member runs, but nothing answers `/health`, `/ready` or `/metrics`. cgroup limits are unit
properties, which systemd does not take from env files; set them per host in a drop-in:

```ini
# /etc/systemd/system/match-member.service.d/limits.conf
[Service]
MemoryMax=12G
CPUQuota=400%
# a state root or journal outside /var/lib/openexchange/match also needs:
#ReadWritePaths=/data/match
```

## Image

```sh
docker build -f deploy/oci/Dockerfile --build-context deploy=deploy -t openexchange/match <dir with match-cluster.jar, LICENSE, NOTICE>
docker run --read-only --tmpfs /tmp --shm-size 1g -v match-state:/var/lib/openexchange/match \
    --env-file cluster.env --env-file member.env --env-file host.env --env-file secrets.env \
    openexchange/match embedded
```

The image runs as uid 10001 with a read-only root; state and the ME journal live on the `/var/lib/openexchange/match` volume. For the
external driver, run the cluster-tools image's `aeronmd` as a sidecar: the member shares its network namespace
(`--network container:<driver>`) and its driver directory (a shared tmpfs volume, `AERON_DIR` in both), and is
started with `external`.

The image ships `LICENSE` and `NOTICE` under `/usr/share/doc/openexchange/match/`; `NOTICE` lists every third-party
component in the jar and the base image, with its licence.

CI publishes the image for linux/amd64 and linux/arm64 as `ghcr.io/openexch/match`, built from the same jar the
publish job uploads. Only a pushed release tag publishes an image; a push to main and a pull request publish none. Each pushed image carries
a GitHub build provenance attestation:

```sh
gh attestation verify oci://ghcr.io/openexch/match:<sha> -R openexch/match
```

## Tests

- `deploy/render-verify.sh [--cluster-tools <checkout>] [--self-test]`: renders a 3-member cluster at stride 0 and
  100, then checks unit identity across hosts, the port rule, the restart and driver wiring,
  `systemd-analyze verify` on every unit, and the launcher (syntax, shellcheck, its refusals). `--self-test` feeds
  each check a broken render and requires it to fail with its message.
- `deploy/oci/smoke.sh --jar <match-cluster.jar> [--cluster-tools-image <image>]`: builds the image and starts a
  one-member cluster in it until `/health` answers 200; with the cluster-tools image it also runs the member on an
  external driver sidecar and requires the member to exit non-zero when the driver is killed.
