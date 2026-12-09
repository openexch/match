# Ingress decode and application failures

Malformed wire input and a failed application callback have different recovery
requirements. A publisher can throw after matching has already consumed an order;
treating that exception as a dropped command would certify partially applied state.

Before dispatch, the demultiplexer checks physical buffer bounds, then that the
template is one it serves on ingress, then that the frame is exactly the layout of
its header's version: the root block of exactly the template's length, each group
entry (EngineConfig markets, ReleaseCommandIds releases) of exactly its length, and
the frame ending where the last field or entry ends, with no trailing byte. One byte
more or less anywhere is refused (`INGRESS REFUSED (frame shape)`, counted in the
decode rejects and in `frameShapeRejectCount`). The one exception is a template-9
frame above the recorded wire ceiling: its later layout is unknown to every member,
so it is held to the known root as a minimum and journaled INVALID. These checks
remain active when Agrona's optional bounds checking is disabled. Decoders also
receive a view limited to the frame, so stale bytes in the backing receive buffer
cannot become an order. Invalid schema versions, unknown templates, malformed
frames and invalid enum bytes are counted, logged with the cluster session id, and
rejected before application; the order schema has no ingress reject message, so
the counter and the log line are the whole answer to the sender. None of them
halts the member.

After a decoded command enters an engine or application callback, any unexpected
RuntimeException or Error is an application fault. This includes exceptions such
as IllegalArgumentException and IndexOutOfBoundsException: their class alone does
not make an already-mutated command malformed input. The demultiplexer latches the
failure and propagates it. The service immediately closes readiness and invokes
its existing hookless process stop (exit code 1), with the command log position
and failure class logged before stopping. It does not wait for repeated failures.

If the process-stop hook returns (as in tests), the failed instance refuses all
further application callbacks, including orders, timers, role changes and
snapshots. Termination cleanup remains permitted. Background work cannot publish
a partially applied log position as complete or reopen readiness.

This is a failure boundary, not an in-memory rollback or automatic command retry.
Recovery requires a fresh process restoring verified state and replaying the
retained command log. A repeatable application defect can fail again on replay;
supervisor restart budgets and operator recovery policy still need separate
qualification. Never delete the failing log or save the partially applied state
as a recovery snapshot.

Tests cover real book mutation and trade-publication failures, poison input,
truncated frames over stale buffers, nonzero offsets, callback classification,
readiness/snapshot fencing, and the actual process exit without shutdown hooks.
Durable command identity/outcome, journal compatibility, and multi-node recovery
acceptance remain separate prerequisites for an OMS recovery cutover.
