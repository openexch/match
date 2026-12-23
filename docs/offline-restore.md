# Offline Match restore drill

Run the shaded jar in a disposable, network-isolated process against a private, read-only copy of a verified export. Set memory and time limits outside the JVM. No driver, cluster, publisher or journal writer is launched.

```sh
java --add-opens java.base/jdk.internal.misc=ALL-UNNAMED \
  -cp match-cluster/target/match-cluster.jar \
  com.match.infrastructure.persistence.MatchRestoreVerifier /data
```

The directory contains two files.

* `snapshot.bin` contains one unchunked Match SnapshotCodec image with recorded config and identity.
* `replay.bin` contains a big-endian OER1 callback export. The header is ASCII OER1, i64 snapshot position, i64 target position, u8 clock (1 ms, 2 µs, 3 ns), i32 callback count and the 32-byte SHA-256 of the writer's independently serialized target image.
* Each callback contains u8 kind, i64 log position, i64 cluster timestamp, i64 ID, i32 payload size and that many bytes (max 16 MiB). Kind 1 opens a session with its recorded principal, 2 closes it with a one-byte Aeron CloseReason, 3 dispatches a session's SBE frame, 4 fires a correlation ID (empty payload) and 5 starts a leadership term, with the app version of the term's leader from the log's term event as an i32. An export whose term callback has no app version is refused: the leader's version is part of the state. Positions must increase strictly from a positive snapshot position and finish exactly at the target. At least one callback is required.

Match images omit container sessions. Choose a window in which every referenced session opens in the export. A missing session fails the drill. Message handling follows normal ingress rules, including drops. The terminal digest compares state, not the number of accepted messages.

Accept only exit zero and one JSON record on stdout. Compare the entire record for two independently pinned reader builds on identical input. Also compare meEpoch, journalSeq (last allocated sequence), tradeId (last allocated trade), liveOrders and liveOrdersSha256 with Core at a drained cut. The latter digest covers distinct live OMS IDs sorted ascending, each encoded as eight big-endian bytes. Equal IDs alone do not establish equal quantities or balances. Core must independently check settlement progress and outstanding commands.

To generate a synthetic partial fill once after packaging, run the following from the repository root and use the same directory for both readers.

```sh
fixture=$(mktemp -d)
java --add-opens java.base/jdk.internal.misc=ALL-UNNAMED \
  -cp match-cluster/target/match-cluster.jar:match-cluster/target/test-classes \
  com.match.infrastructure.persistence.MatchRestoreVerifierTest "$fixture"
```

Append `genesis` after the fixture directory to generate the empty Core pairing case (epoch 24301, journal sequence 1, no trades and no live orders). It replays a session open and a timer. The default partial fill covers actual order processing.

A build predating this CLI needs the two verifier source files compiled against that revision. Record that distinction when reporting results. This exercise does not start an older member. Raw Aeron archive extraction, authenticated export provenance, complete callback capture, and recovery to arbitrary positions remain unproven. Increasing callback positions alone cannot detect omitted callbacks.
