// SPDX-License-Identifier: Apache-2.0
/*
 * Copyright 2023 Adaptive Financial Consulting
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.match.infrastructure.persistence;

import com.match.application.engine.Engine;
import com.match.infrastructure.generated.MessageHeaderDecoder;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import java.nio.ByteOrder;

/**
 * Ultra-low latency SBE demultiplexer.
 * ZERO allocations, ZERO string parsing in hot path.
 *
 * <p>The ingress gate runs on log apply, on every member and on every replay (Aeron appends ingress without reading
 * it), so every member must judge a frame alike: a change to what it accepts is a member compatibility generation
 * change ({@link MatchMemberCompat}, g3.0 for the exact layout, g8.0 for order schema 15 only), never a level within
 * one, and a new generation starts from a clean genesis.</p>
 *
 * <p><b>A header version is judged by the recorded wire ceiling first, not by the jar.</b> Before a genesis nothing is
 * recorded, and every build takes the lowest order wire of the member generation
 * ({@link com.match.application.engine.EngineConfigState#MIN_MAX_WIRE_VERSION}, 15) as the ceiling, for every template.
 * Judged by the jar's range, an older member would drop the genesis that a newer one applies. A sender therefore never
 * stamps its own newest version: it stamps the version of the frames it receives from the engine, and 15 until the
 * first one. 15 is accepted in every state.</p>
 */
public class SbeDemuxer {
    private final Engine engine;
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final UnsafeBuffer frame = new UnsafeBuffer();

    // P1.5 diag counter (match#32): durable CREATE commands handed to the engine (template 9,
    // kind CREATE, past every demuxer gate). Plain long: written and read on the cluster service
    // thread only.
    private long createOrderCount;

    // Ingress-reject counters. Plain longs, same discipline as createOrderCount:
    // written only on the cluster service (agent) thread, read by the /metrics scraper via
    // NodeMetrics.acquire(). NOT replicated state and NOT snapshotted — pure local
    // observability. The DROP they record is deterministic: identical bytes are dropped
    // identically on every replica, so consensus is unaffected.
    private long schemaRejectCount;  // header schemaId/version outside this build's supported range
    private long decodeRejectCount;  // a body decode threw (e.g. out-of-range enum byte) — poison input, expected
    private long applyErrorCount;
    // Frames above the wire ceiling (recordedCeiling()). After the genesis a template 9 whose
    // known prefix is a valid intent is journaled INVALID (record 3 result 8); before it, it is the
    // pre-config drop. Every other template is a counted drop. Same discipline as the reject counters.
    private long aboveCeilingInvalidCount;
    private long aboveCeilingDropCount;
    // Frames whose template id this build does not serve on ingress (retired ids such as 1-3 and
    // 28, egress-only ids, anything unknown). Same discipline as the reject counters.
    private long unknownTemplateDropCount;
    // Frames whose root block, group entries or total length are not exactly the layout of the header's version
    // (counted in decodeRejectCount as well). Same discipline.
    private long frameShapeRejectCount;
    // Frames refused because the class of their session may not send them. Same discipline.
    private long unauthorizedRejectCount;

    // Pooled template-9 and template-10 decoders, the reusable intent view and
    // the release entry scratch (record 4 cap 48), so the durable path allocates nothing.
    private final com.match.infrastructure.generated.DurableOrderCommandDecoder durableDecoder =
            new com.match.infrastructure.generated.DurableOrderCommandDecoder();
    private final com.match.infrastructure.generated.ReleaseCommandIdsDecoder releaseDecoder =
            new com.match.infrastructure.generated.ReleaseCommandIdsDecoder();
    private final com.match.domain.commands.MutableDurableIntent durableView =
            new com.match.domain.commands.MutableDurableIntent();
    /** A template-10 frame with more entries is a frame-bounds reject. */
    static final int MAX_RELEASE_ENTRIES = Engine.MAX_RELEASE_ENTRIES;
    private final long[] releaseHigh = new long[MAX_RELEASE_ENTRIES];
    private final long[] releaseFloor = new long[MAX_RELEASE_ENTRIES];
    private final int[] releaseScope = new int[MAX_RELEASE_ENTRIES];
    // Service-thread only. Once a command may have partially applied, this instance cannot
    // establish another applied prefix. Decode-only poison never enters this state.
    private boolean applying;
    private boolean applyFailed;

    // The wire identity every ingress frame must carry. All order-schema messages share the
    // schema id, so a single header gate covers every template. The version gate is a RANGE
    // [MIN_SUPPORTED_SCHEMA_VERSION, maxSupportedVersion], not an exact match: additive
    // schema evolution must let an older-but-supported producer keep flowing during a rolling
    // upgrade instead of forcing a lockstep multi-repo deploy.
    private static final int EXPECTED_SCHEMA_ID = MessageHeaderDecoder.SCHEMA_ID;

    // Floor of the supported ingress version range: 15, the order schema of this clean genesis. A log of
    // this genesis holds no earlier frame and no earlier producer speaks to it, so a pre-15 frame is dropped by the
    // header gate before any body decode. Package-private so the gate tests track the real constant.
    static final int MIN_SUPPORTED_SCHEMA_VERSION = 15;

    /**
     * The root block of {@code templateId} at header {@code version}, -1 for a template this build does not serve
     * on ingress. Every version of the supported range (15 up) has the generated BLOCK_LENGTH, so the version does
     * not change it today; a frame of an in-range version is held to exactly it. An above-ceiling template 9 is held
     * to it as a minimum: SBE is append-only, so its first root bytes keep their meaning in every later version.
     */
    static int blockLength(final int templateId, final int version) {
        switch (templateId) {
            case com.match.infrastructure.generated.DurableOrderCommandDecoder.TEMPLATE_ID:
                return com.match.infrastructure.generated.DurableOrderCommandDecoder.BLOCK_LENGTH;
            case com.match.infrastructure.generated.EngineConfigDecoder.TEMPLATE_ID:
                return com.match.infrastructure.generated.EngineConfigDecoder.BLOCK_LENGTH;
            case com.match.infrastructure.generated.AddMarketDecoder.TEMPLATE_ID:
                return com.match.infrastructure.generated.AddMarketDecoder.BLOCK_LENGTH;
            case com.match.infrastructure.generated.PrepareMarketDecoder.TEMPLATE_ID:
                return com.match.infrastructure.generated.PrepareMarketDecoder.BLOCK_LENGTH;
            case com.match.infrastructure.generated.ReleaseCommandIdsDecoder.TEMPLATE_ID:
                return com.match.infrastructure.generated.ReleaseCommandIdsDecoder.BLOCK_LENGTH;
            case com.match.infrastructure.generated.RequestJournalHeadDecoder.TEMPLATE_ID:
                return com.match.infrastructure.generated.RequestJournalHeadDecoder.BLOCK_LENGTH;
            default:
                return -1;
        }
    }

    /** The entry block of the one repeating group of {@code templateId}, -1 for a template without one. */
    static int groupEntryLength(final int templateId, final int version) {
        switch (templateId) {
            case com.match.infrastructure.generated.EngineConfigDecoder.TEMPLATE_ID:
                return com.match.infrastructure.generated.EngineConfigDecoder.MarketsDecoder.sbeBlockLength();
            case com.match.infrastructure.generated.ReleaseCommandIdsDecoder.TEMPLATE_ID:
                return com.match.infrastructure.generated.ReleaseCommandIdsDecoder.ReleasesDecoder.sbeBlockLength();
            default:
                return -1;
        }
    }

    // Loud-log the first reject of each kind, then one in every REJECT_LOG_INTERVAL and no more than the budget
    // of all kinds together, so a storm of poison frames cannot flood the log. Every line carries the count.
    private static final long REJECT_LOG_INTERVAL = 1000L;
    private final LineBudget rejectLines = new LineBudget();
    private long rejectLineWindow = java.util.concurrent.TimeUnit.MILLISECONDS.toMicros(LineBudget.WINDOW_MS);

    /** {@link LineBudget#WINDOW_MS} in the unit of the cluster time. */
    void rejectLineWindow(final long window) {
        rejectLineWindow = window;
    }

    private boolean shouldLogReject(final long tally) {
        return tally == 1
                || tally % REJECT_LOG_INTERVAL == 0 && rejectLines.take(engine.logTime(), rejectLineWindow);
    }

    /** Receives logged RequestJournalHead questions with the session that asked. */
    public interface JournalHeadRequestHandler {
        void onJournalHeadRequest(long clusterSessionId, long checkTerm, long checkTimeUs);
    }

    private final com.match.infrastructure.generated.RequestJournalHeadDecoder requestJournalHeadDecoder =
            new com.match.infrastructure.generated.RequestJournalHeadDecoder();
    private JournalHeadRequestHandler journalHeadRequestHandler;

    public void setJournalHeadRequestHandler(JournalHeadRequestHandler handler) {
        this.journalHeadRequestHandler = handler;
    }

    // ---- Slice C: EngineConfig ingress + the refusal before the genesis ----

    /** Slice C: receives logged EngineConfig commands, decoded and normalized (markets sorted). */
    public interface EngineConfigHandler {
        void onEngineConfig(com.match.application.engine.EngineConfigState config);
    }

    private final com.match.infrastructure.generated.EngineConfigDecoder engineConfigDecoder =
            new com.match.infrastructure.generated.EngineConfigDecoder();
    private EngineConfigHandler engineConfigHandler;

    /**
     * Receives logged AddMarket commands, and through a second instance PrepareMarket's, before a genesis too (the
     * state machine refuses those).
     */
    public interface AddMarketHandler {
        void onAddMarket(long genesisId, long expectedConfigVersion,
                         com.match.application.engine.EngineConfigState.MarketDef market);
    }

    private final com.match.infrastructure.generated.AddMarketDecoder addMarketDecoder =
            new com.match.infrastructure.generated.AddMarketDecoder();
    private AddMarketHandler addMarketHandler;
    private final com.match.infrastructure.generated.PrepareMarketDecoder prepareMarketDecoder =
            new com.match.infrastructure.generated.PrepareMarketDecoder();
    private AddMarketHandler prepareMarketHandler;

    public void setPrepareMarketHandler(AddMarketHandler handler) {
        this.prepareMarketHandler = handler;
    }

    public void setAddMarketHandler(AddMarketHandler handler) {
        this.addMarketHandler = handler;
    }

    // Order and release commands refused before the genesis (no config recorded, no engines).
    // Deterministic: every replica sees the same empty engine set at the same log position.
    private long preConfigOrderRejectCount;

    public void setEngineConfigHandler(EngineConfigHandler handler) {
        this.engineConfigHandler = handler;
    }

    // The highest header version this jar accepts, from its version table. A
    // field, not the constant, only so a test can stand in for a later jar (the
    // ceiling rule must not depend on it).
    private final int maxSupportedVersion;

    public SbeDemuxer(Engine engine) {
        this(engine, engine.behaviors().maxOrderWire());
    }

    /** Test seam: a demuxer that accepts header versions up to {@code maxSupportedVersion}. */
    SbeDemuxer(Engine engine, int maxSupportedVersion) {
        this.engine = engine;
        this.maxSupportedVersion = maxSupportedVersion;
    }

    /**
     * The session-class code of a trusted in-process caller. Passes every class
     * check; never a wire class. For in-process tests and tools only, as the core's {@code dispatchTrusted}.
     */
    static final int TRUSTED = -1;

    /**
     * Dispatch a frame from a session of class {@code classCode} (a {@code ClusterSessionClass} code read from
     * the session's replicated principal). The service halts on class 0 before it calls this;
     * a class-0 frame that reaches the demuxer anyway is refused like an unauthorized one.
     */
    public void dispatch(final int classCode, final DirectBuffer buffer, final int offset, final int length,
                         final long timestamp) {
        dispatch(classCode, -1L, buffer, offset, length, timestamp);
    }

    /**
     * As {@link #dispatch(int, DirectBuffer, int, int, long)}; {@code clusterSessionId} names the session in logs and
     * is the one that asked for a journal head.
     */
    public void dispatch(final int classCode, final long clusterSessionId, final DirectBuffer buffer,
                         final int offset, final int length, final long timestamp) {
        if (classCode == TRUSTED) {
            throw new IllegalArgumentException("TRUSTED is not a wire class; use dispatchTrusted");
        }
        dispatchAs(classCode, clusterSessionId, buffer, offset, length, timestamp);
    }

    /**
     * In-process dispatch that bypasses the session-class checks (every other gate unchanged). For tests and tools
     * that hold no ClientSession; never reached from the log.
     */
    public void dispatchTrusted(final DirectBuffer buffer, final int offset, final int length, final long timestamp) {
        dispatchAs(TRUSTED, -1L, buffer, offset, length, timestamp);
    }

    /**
     * Dispatch a message to the appropriate handler.
     * ZERO allocations, direct primitive access.
     */
    private void dispatchAs(final int classCode, final long clusterSessionId, final DirectBuffer buffer,
                            final int offset, final int length, final long timestamp) {
        if (applyFailed) {
            throw new IllegalStateException("Ingress application already failed; restart required");
        }
        if (offset < 0 || length < MessageHeaderDecoder.ENCODED_LENGTH
                || offset > buffer.capacity() || length > buffer.capacity() - offset) {
            rejectFrameBounds();
            return;
        }

        frame.wrap(buffer, offset, length);
        headerDecoder.wrap(frame, 0);

        // Schema/version gate. A frame whose header is outside the supported range is
        // dropped BEFORE any body decode — no generated accessor runs, so a stale or skewed
        // frame can never reach an out-of-range enum. The version check is a RANGE, not an
        // exact match: additive schema evolution must let an older-but-supported producer keep
        // flowing during a rolling upgrade; anything below the floor (pre-range history) or
        // above this build's newest version (fields it cannot decode) is still dropped here.
        final int schemaId = headerDecoder.schemaId();
        final int version = headerDecoder.version();
        // A frame above the recorded ceiling (before a genesis: the generation's lowest wire)
        // is decided from the header and that ceiling only, never by this
        // jar's supported version, so every member journals the same record at the same
        // position whatever its jar. It runs ahead of the version drop below: a later jar whose
        // supported version exceeds the recorded ceiling must still journal INVALID, exactly
        // like the members still at the ceiling. Cost on the hot path: one field
        // read and a null check.
        // The schema id first (another schema never reaches the ceiling rule), then the shared wire gate: above the
        // recorded ceiling, then this jar's range.
        final com.openexchange.cluster.WireCeiling.Verdict verdict = schemaId != EXPECTED_SCHEMA_ID
                ? com.openexchange.cluster.WireCeiling.Verdict.DROP_OUT_OF_RANGE
                : com.openexchange.cluster.WireCeiling.gate(version, recordedCeiling(), MIN_SUPPORTED_SCHEMA_VERSION,
                        maxSupportedVersion);
        boolean aboveCeiling = false;
        if (verdict == com.openexchange.cluster.WireCeiling.Verdict.DROP_ABOVE_CEILING) {
            if (headerDecoder.templateId()
                    != com.match.infrastructure.generated.DurableOrderCommandDecoder.TEMPLATE_ID) {
                final long n = ++aboveCeilingDropCount;
                if (shouldLogReject(n)) {
                    System.err.println("INGRESS REFUSED (above ceiling): templateId=" + headerDecoder.templateId()
                            + " version=" + version + " is above the "
                            + (engine.configured() ? "recorded maxWireVersion=" : "wire ceiling before a genesis=")
                            + recordedCeiling() + " clusterSessionId=" + clusterSessionId
                            + "; aboveCeilingDrops=" + n);
                }
                return;
            }
            aboveCeiling = true;
        }
        if (verdict == com.openexchange.cluster.WireCeiling.Verdict.DROP_OUT_OF_RANGE) {
            final long n = ++schemaRejectCount;
            if (shouldLogReject(n)) {
                System.err.println("INGRESS REFUSED (schema): schemaId=" + schemaId
                        + " version=" + version + " templateId=" + headerDecoder.templateId()
                        + " clusterSessionId=" + clusterSessionId
                        + "; this build speaks schemaId=" + EXPECTED_SCHEMA_ID + " versions "
                        + MIN_SUPPORTED_SCHEMA_VERSION + ".." + maxSupportedVersion
                        + "; schemaRejects=" + n);
            }
            return;
        }

        // A template this build does not serve on ingress (retired, egress-only, unknown): refused before any length
        // rule (it has no layout here), on every member and for every class alike.
        final int templateId = headerDecoder.templateId();
        final int root = blockLength(templateId, version);
        if (root < 0) {
            dropUnknownTemplate(clusterSessionId, length);
            return;
        }
        // The declared frame, not the backing receive buffer (which can contain old commands beyond length), is
        // exactly the layout of the header's version: the root block, the group entries, and the end of the frame
        // where the last field or entry ends (no trailing byte). Explicit checks remain effective with Agrona bounds
        // checks disabled. An above-ceiling template 9 is the one exception: a later version's layout is unknown to
        // every member, so it is held to the root as a minimum and decoded by its known prefix (journaled INVALID).
        final int header = MessageHeaderDecoder.ENCODED_LENGTH;
        final int block = headerDecoder.blockLength();
        if (aboveCeiling) {
            if (block < root || block > length - header) {
                refuseShape(clusterSessionId, "above-ceiling block length " + block + " (the known root is " + root
                        + ", frame length " + length + ")");
                return;
            }
        } else {
            if (block != root || block > length - header) {
                refuseShape(clusterSessionId, "block length " + block + " (version " + version + " root is " + root
                        + ", frame length " + length + ")");
                return;
            }
            int end = header + block;
            final int entry = groupEntryLength(templateId, version);
            if (entry > 0) {
                if (length - end < 4) {
                    refuseShape(clusterSessionId, "no group header (frame length " + length + ")");
                    return;
                }
                final int groupBlock = Short.toUnsignedInt(frame.getShort(end, ByteOrder.LITTLE_ENDIAN));
                final int count = Short.toUnsignedInt(frame.getShort(end + 2, ByteOrder.LITTLE_ENDIAN));
                if (groupBlock != entry || (long) groupBlock * count > length - end - 4) {
                    refuseShape(clusterSessionId, "group entry " + groupBlock + " x " + count + " (version " + version
                            + " entry is " + entry + ", frame length " + length + ")");
                    return;
                }
                end += 4 + groupBlock * count;
            }
            if (end != length) {
                refuseShape(clusterSessionId, "frame length " + length + " (the message ends at " + end + ")");
                return;
            }
        }

        // The session class decides, after the header, schema, ceiling-drop
        // and frame/group-bounds gates and before any body decode, so a refused frame mutates nothing,
        // journals nothing (no above-ceiling INVALID either), consumes no journalSeq and sends no egress.
        // Reads the replicated principal and the recorded behaviour only: every member decides alike.
        if (classCode != TRUSTED && !authorised(classCode, headerDecoder.templateId())) {
            refuseUnauthorized(classCode, clusterSessionId);
            return;
        }

        // Non-throwing body decode. The generated enum accessors OrderSide.get()/
        // OrderType.get() throw IllegalArgumentException on an out-of-range byte; that
        // exception used to escape to Aeron and, on repeat, trip match's
        // IDENTICAL_ERROR_EXIT_THRESHOLD halt(2), crash-looping the node on replay. Now ANY
        // decode failure is counted, loud-logged, and the frame is dropped deterministically.
        // Decode failures before application are dropped. Unexpected apply failures escape to
        // the service's immediate failure/exit fence; they must not be counted as poison input.
        // No allocations are introduced on the normal dispatch path.
        try {
            switch (headerDecoder.templateId()) {
                case com.match.infrastructure.generated.DurableOrderCommandDecoder.TEMPLATE_ID:
                    // Before the genesis (no config, no engines) there is no epoch: counted drop
                    // on every replica, nothing journaled, nothing applied, never an apply failure.
                    if (!engine.configured()) {
                        handlePreConfigDrop("DurableOrderCommand",
                                "no epoch is bound yet, so nothing is journaled; the core command stays pending");
                        break;
                    }
                    // The generated decoder reads with the frame's own blockLength and version;
                    // an above-ceiling frame decodes its known prefix exactly like a supported
                    // frame, with the same identity and range checks (the UPDATE-only rule included).
                    // One pooled decoder (wrap resets every cursor). Poison = decode reject below.
                    final var d = durableDecoder.wrapAndApplyHeader(frame,0,headerDecoder);
                    final int timeInForce = d.timeInForce();
                    if (timeInForce > 2) {
                        throw new IllegalArgumentException("timeInForce " + timeInForce);
                    }
                    final long expectedOldRemaining = d.expectedOldRemaining();
                    if (expectedOldRemaining < 0) {
                        throw new IllegalArgumentException("expectedOldRemaining " + expectedOldRemaining);
                    }
                    dispatchDurable(d, version, timeInForce, expectedOldRemaining, aboveCeiling, timestamp);
                    break;
                case com.match.infrastructure.generated.RequestJournalHeadDecoder.TEMPLATE_ID:
                    // A question that goes through the log: every member applies it, nothing changes, and only the
                    // leader answers. Served before the genesis too (head 0).
                    requestJournalHeadDecoder.wrapAndApplyHeader(frame, 0, headerDecoder);
                    if (journalHeadRequestHandler != null) {
                        final long checkTerm = requestJournalHeadDecoder.checkTerm();
                        final long checkTimeUs = requestJournalHeadDecoder.checkTimeUs();
                        applying = true;
                        journalHeadRequestHandler.onJournalHeadRequest(clusterSessionId, checkTerm, checkTimeUs);
                    }
                    break;

                case com.match.infrastructure.generated.EngineConfigDecoder.TEMPLATE_ID:
                    // Slice C: the engine-creation config as a logged command. Cold path —
                    // allocation is fine. Decode failures (poison enum byte, truncation) fall
                    // into the SAME non-throwing catch blocks below as every other template
                    // (the #202 pattern): counted, loud-logged, dropped — never rethrown.
                    handleEngineConfig(frame, 0);
                    break;

                case com.match.infrastructure.generated.AddMarketDecoder.TEMPLATE_ID:
                    handleAddMarket();
                    break;

                case com.match.infrastructure.generated.PrepareMarketDecoder.TEMPLATE_ID:
                    handlePrepareMarket();
                    break;

                case com.match.infrastructure.generated.ReleaseCommandIdsDecoder.TEMPLATE_ID:
                    // Before the genesis: the counted pre-config drop (no ledger, no journal).
                    if (!engine.configured()) {
                        handlePreConfigDrop("ReleaseCommandIds", "no ledger exists yet, nothing to release");
                        break;
                    }
                    dispatchRelease(timestamp);
                    break;

                default:
                    // Unreachable: blockLength refused every template this switch does not serve.
                    throw new IllegalStateException("template " + headerDecoder.templateId() + " passed the layout gate");
            }
        } catch (final RuntimeException | Error failure) {
            if (!applying && (failure instanceof IllegalArgumentException
                    || failure instanceof IndexOutOfBoundsException)) {
                // Malformed input was rejected BEFORE any application callback. Dropping it is
                // deterministic and safe; replay must not enter a poison-message crash loop.
                final long n = ++decodeRejectCount;
                if (shouldLogReject(n)) {
                    System.err.println("INGRESS DROP (decode): templateId=" + headerDecoder.templateId()
                            + " type=" + failure.getClass().getSimpleName() + "; decodeRejects=" + n);
                }
            } else {
                // Even IllegalArgumentException/IndexOutOfBoundsException can come from a
                // publisher or mutated engine. Never relabel those as malformed wire input.
                applyFailed = true;
                final long n = ++applyErrorCount;
                System.err.println("INGRESS APPLY FAILED: templateId=" + headerDecoder.templateId()
                        + " type=" + failure.getClass().getName() + "; applyErrors=" + n
                        + "; restart required before any further application");
                throw failure;
            }
        } finally {
            applying = false;
        }
    }

    public long createOrderCount() {
        return createOrderCount;
    }

    /**
     * A template-9 frame after the genesis. The base rules (the record 3
     * echo is reader-valid) are checked on the pooled view without building a record; a violation
     * stays the counted decode drop (no normalized echo). Then the
     * above-ceiling INVALID, then the engine's B1-B7.
     */
    private void dispatchDurable(final com.match.infrastructure.generated.DurableOrderCommandDecoder d,
                                             final int version, final int timeInForce,
                                             final long expectedOldRemaining, final boolean aboveCeiling,
                                             final long timestamp) {
        final long idHigh = d.commandIdHigh();
        final long idLow = d.commandIdLow();
        final long userId = d.userId();
        final long omsOrderId = d.omsOrderId();
        final long oldOrderId = d.oldOrderId();
        final int marketId = d.marketId();
        final int kind = d.commandKind();
        final int type = d.orderType();
        final int side = d.orderSide();
        if (!com.match.domain.commands.DurableOrderIntent.isValid(idHigh, idLow, userId, omsOrderId, oldOrderId,
                marketId, kind, type, side, timeInForce, expectedOldRemaining)) {
            rejectDecode();
            return;
        }
        durableView.set(idHigh, idLow, userId, omsOrderId, oldOrderId, d.price(), d.quantity(), d.budget(),
                marketId, kind, type, side, timeInForce, expectedOldRemaining);
        applying = true;
        if (aboveCeiling) {
            // Record 3 result 8: no capacity, no ledger, no apply.
            engine.journalInvalid(durableView, timestamp);
            final long n = ++aboveCeilingInvalidCount;
            if (shouldLogReject(n)) {
                System.err.println("INGRESS INVALID (above ceiling): DurableOrderCommand version="
                        + version + " above the recorded maxWireVersion="
                        + engine.getEngineConfig().maxWireVersion
                        + " journaled as INVALID; aboveCeilingInvalid=" + n);
            }
            return;
        }
        final long repeats = engine.suppressedDuplicateCount() + engine.releasedCount();
        // The time limit goes beside the view: it is no part of the command's identity. Its rule is the engine's
        // (INVALID), not a decode drop. Always inside the frame: the header gate refuses versions below 15 (the
        // field came with 14) and the length gate a block shorter than this build's.
        engine.acceptDurableV2(durableView, d.executeBeforeUs(), timestamp);
        // Every forwarder sends every order: a repeat of a recorded or released one is no further order.
        if (kind == Engine.CMD_CREATE && engine.suppressedDuplicateCount() + engine.releasedCount() == repeats) {
            createOrderCount++;
        }
    }

    /**
     * Template 10 after the genesis. All-or-nothing validation before any
     * mutation: more than 48 entries is a frame-bounds reject; {@code releaseSeq < 0} or any entry
     * with {@code commandIdHigh < 1}, {@code idLowFloor < 0} or a raw scope outside 0..1 is a
     * counted decode reject (no entry applied, nothing journaled). 0 entries is a legal all-NOOP
     * frame.
     */
    private void dispatchRelease(final long timestamp) {
        releaseDecoder.wrapAndApplyHeader(frame, 0, headerDecoder);
        final long releaseSeq = releaseDecoder.releaseSeq();
        final com.match.infrastructure.generated.ReleaseCommandIdsDecoder.ReleasesDecoder group =
                releaseDecoder.releases();
        final int count = group.count();
        if (count > MAX_RELEASE_ENTRIES) {
            rejectFrameBounds();
            return;
        }
        boolean valid = releaseSeq >= 0;
        for (int i = 0; i < count; i++) {
            group.next();
            final long high = group.commandIdHigh();
            final long floor = group.idLowFloor();
            final int scope = group.scopeRaw();
            if (high < 1 || floor < 0 || scope > 1) {
                valid = false;
            }
            releaseHigh[i] = high;
            releaseFloor[i] = floor;
            releaseScope[i] = scope;
        }
        if (!valid) {
            rejectDecode();
            return;
        }
        applying = true;
        engine.applyRelease(releaseSeq, count, releaseHigh, releaseFloor, releaseScope);
    }

    /**
     * What each session class may send (class 0 is the service's halt, before this; any other template id
     * falls through to the counted unknown-template drop). Codes are {@code ClusterSessionClass}
     * values: 1 GATEWAY, 2 FORWARDER, 4 ADMIN, 7 REPLICA; 3, 5 and 6 are never minted by the ME key table and
     * authorise nothing. Allocation-free.
     */
    private boolean authorised(final int classCode, final int templateId) {
        switch (templateId) {
            case com.match.infrastructure.generated.EngineConfigDecoder.TEMPLATE_ID:
            case com.match.infrastructure.generated.AddMarketDecoder.TEMPLATE_ID:
            case com.match.infrastructure.generated.PrepareMarketDecoder.TEMPLATE_ID:
                return classCode == CLASS_ADMIN; // ADMIN alone, in every state
            case com.match.infrastructure.generated.DurableOrderCommandDecoder.TEMPLATE_ID:
            case com.match.infrastructure.generated.ReleaseCommandIdsDecoder.TEMPLATE_ID:
                if (classCode <= 0 || classCode == CLASS_REPLICA) {
                    return false; // no class, or a replica
                }
                return classCode == CLASS_FORWARDER; // FORWARDER alone
            case com.match.infrastructure.generated.RequestJournalHeadDecoder.TEMPLATE_ID:
                // A read: a core's start check asks it, and a tool before it adds a market. No other right with it.
                return classCode == CLASS_FORWARDER || classCode == CLASS_ADMIN;
            default:
                return true; // not served, the switch's counted unknown-template drop, every class
        }
    }

    static final int CLASS_GATEWAY = 1;
    static final int CLASS_FORWARDER = 2;
    static final int CLASS_ADMIN = 4;
    static final int CLASS_REPLICA = 7;

    /** Counted, rate-limited log; no mutation, journal, journalSeq, egress or close. */
    private void refuseUnauthorized(final int classCode, final long clusterSessionId) {
        final long n = ++unauthorizedRejectCount;
        if (shouldLogReject(n)) {
            System.err.println("INGRESS UNAUTHORIZED: templateId=" + headerDecoder.templateId()
                    + " sessionClass=" + classCode + " clusterSessionId=" + clusterSessionId
                    + " configured=" + engine.configured() + "; unauthorizedRejects=" + n);
        }
    }

    /** Scrapeable (match_ingress_unauthorized_total): frames refused by the session-class rows. */
    public long unauthorizedRejectCount() {
        return unauthorizedRejectCount;
    }

    /**
     * Counted, rate-limited log naming the session, no mutation, no egress, no journal. The order schema has no
     * ingress reject message, so the counter and the log line are the whole answer.
     */
    private void dropUnknownTemplate(final long clusterSessionId, final int length) {
        final long n = ++unknownTemplateDropCount;
        if (shouldLogReject(n)) {
            System.err.println("INGRESS REFUSED (unknown template): templateId=" + headerDecoder.templateId()
                    + " version=" + headerDecoder.version() + " length=" + length + " clusterSessionId="
                    + clusterSessionId + " is not served on ingress; unknownTemplateDrops=" + n);
        }
    }

    /** A frame not exactly the layout of its version: counted as a decode reject and a shape reject, logged. */
    private void refuseShape(final long clusterSessionId, final String what) {
        final long n = ++decodeRejectCount;
        final long shapes = ++frameShapeRejectCount;
        if (shouldLogReject(shapes)) {
            System.err.println("INGRESS REFUSED (frame shape): templateId=" + headerDecoder.templateId() + " " + what
                    + " clusterSessionId=" + clusterSessionId + "; frameShapeRejects=" + shapes
                    + " decodeRejects=" + n);
        }
    }

    /** Frames refused because they are not exactly the layout of the header's version (within decodeRejectCount). */
    public long frameShapeRejectCount() {
        return frameShapeRejectCount;
    }

    /** Scrapeable (match_ingress_unknown_template_drops_total): frames of a template not served on ingress. */
    public long unknownTemplateDropCount() {
        return unknownTemplateDropCount;
    }

    /** A counted decode drop decided without an exception (same counter and log as the catch path). */
    private void rejectDecode() {
        final long n = ++decodeRejectCount;
        if (shouldLogReject(n)) {
            System.err.println("INGRESS DROP (decode): templateId=" + headerDecoder.templateId()
                    + " type=validation; decodeRejects=" + n);
        }
    }

    /**
     * The ceiling the wire gate reads: the recorded {@code maxWireVersion}. With nothing recorded, the lowest order
     * wire of the member generation: a constant that every build of the generation has, not this jar's newest version.
     */
    private long recordedCeiling() {
        return engine.configured() ? engine.getEngineConfig().maxWireVersion
                : com.match.application.engine.EngineConfigState.MIN_MAX_WIRE_VERSION;
    }

    /** Scrapeable (match_ingress_above_ceiling_invalid_total): template-9 frames above the
     *  recorded ceiling journaled as INVALID. */
    public long aboveCeilingInvalidCount() {
        return aboveCeilingInvalidCount;
    }

    /** Scrapeable (match_ingress_above_ceiling_drops_total): frames of any other template above
     *  the recorded ceiling (before a genesis: the generation's lowest wire), dropped without mutation or journal. */
    public long aboveCeilingDropCount() {
        return aboveCeilingDropCount;
    }

    private void rejectFrameBounds() {
        final long n = ++decodeRejectCount;
        if (shouldLogReject(n)) {
            System.err.println("INGRESS DROP (frame bounds); decodeRejects=" + n);
        }
    }

    /** Scrapeable (match_ingress_schema_rejects_total): frames dropped for a schemaId mismatch or
     *  a version outside the supported range, before any body decode. */
    public long schemaRejectCount() {
        return schemaRejectCount;
    }

    /** Scrapeable (match_ingress_decode_rejects_total): frames dropped for a body-decode failure,
     *  e.g. an out-of-range enum byte. Expected under poison/skewed input. */
    public long decodeRejectCount() {
        return decodeRejectCount;
    }

    /** Scrapeable apply faults. A nonzero count fences dispatch until process restart. */
    public long applyErrorCount() {
        return applyErrorCount;
    }

    /** Scrapeable (match_preconfig_order_rejects_total): order and release commands refused
     *  before the genesis — arrived before any EngineConfig, so no engine existed to serve them. */
    public long preConfigOrderRejectCount() {
        return preConfigOrderRejectCount;
    }

    /** The pre-genesis refusal: counted, logged, deterministic drop (no egress, no journal). */
    private void handlePreConfigDrop(String what, String why) {
        final long n = ++preConfigOrderRejectCount;
        if (shouldLogReject(n)) {
            System.err.println("INGRESS REJECT (pre-config): " + what + " before any EngineConfig —"
                    + " no engine exists yet, " + why + "; preConfigOrderRejects=" + n);
        }
    }

    /**
     * Slice C: decode a logged EngineConfig command into a normalized {@link
     * com.match.application.engine.EngineConfigState} (markets sorted by marketId) and hand it to
     * the state machine. Wire-level poison (an out-of-range EngineImpl byte, truncation) throws
     * out of the generated accessors and is caught by dispatch's existing #202 catch blocks;
     * SEMANTIC validity (capacity ranges, duplicate markets, price bands) is the state machine's
     * deterministic reject, so it is counted apart from decode drops.
     */
    private void handleEngineConfig(DirectBuffer buffer, int offset) {
        engineConfigDecoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
        final long configVersion = engineConfigDecoder.configVersion();
        final String impl = toEngineImplName(engineConfigDecoder.impl());
        final long bookCapacity = engineConfigDecoder.bookCapacity();
        final long maxMatchesPerOrder = engineConfigDecoder.maxMatchesPerOrder();
        final long maxOrdersPerLevel = engineConfigDecoder.maxOrdersPerLevel();
        // Read as encoded (no range rule here; the state machine validates).
        final long behaviorVersion = engineConfigDecoder.behaviorVersion();
        final long commandLedgerCapacity = engineConfigDecoder.commandLedgerCapacity();
        final long genesisId = engineConfigDecoder.genesisId();
        final long maxWireVersion = engineConfigDecoder.maxWireVersion();

        final java.util.ArrayList<com.match.application.engine.EngineConfigState.MarketDef> defs =
                new java.util.ArrayList<>();
        for (final com.match.infrastructure.generated.EngineConfigDecoder.MarketsDecoder m
                : engineConfigDecoder.markets()) {
            defs.add(new com.match.application.engine.EngineConfigState.MarketDef(
                    m.marketId(), m.symbol(), m.minPrice(), m.maxPrice(), m.tickSize()));
        }

        if (engineConfigHandler != null) {
            final var config = com.match.application.engine.EngineConfigState.of(
                    configVersion, impl, bookCapacity, maxMatchesPerOrder, maxOrdersPerLevel,
                    defs.toArray(new com.match.application.engine.EngineConfigState.MarketDef[0]),
                    behaviorVersion, commandLedgerCapacity, genesisId, maxWireVersion);
            applying = true;
            engineConfigHandler.onEngineConfig(config);
        }
    }

    /** Cold path. A replica without the handler would leave the others at this entry, so its absence is a failure. */
    private void handleAddMarket() {
        addMarketDecoder.wrapAndApplyHeader(frame, 0, headerDecoder);
        final long genesisId = addMarketDecoder.genesisId();
        final long expectedConfigVersion = addMarketDecoder.expectedConfigVersion();
        final var market = new com.match.application.engine.EngineConfigState.MarketDef(addMarketDecoder.marketId(),
                addMarketDecoder.symbol(), addMarketDecoder.minPrice(), addMarketDecoder.maxPrice(),
                addMarketDecoder.tickSize());
        applying = true;
        if (addMarketHandler == null) {
            throw new IllegalStateException("AddMarket without a handler");
        }
        addMarketHandler.onAddMarket(genesisId, expectedConfigVersion, market);
    }

    /** Cold path. Without a handler nothing is prepared: the command has no replicated effect to miss. */
    private void handlePrepareMarket() {
        prepareMarketDecoder.wrapAndApplyHeader(frame, 0, headerDecoder);
        final long genesisId = prepareMarketDecoder.genesisId();
        final long expectedConfigVersion = prepareMarketDecoder.expectedConfigVersion();
        final var market = new com.match.application.engine.EngineConfigState.MarketDef(prepareMarketDecoder.marketId(),
                prepareMarketDecoder.symbol(), prepareMarketDecoder.minPrice(), prepareMarketDecoder.maxPrice(),
                prepareMarketDecoder.tickSize());
        applying = true;
        if (prepareMarketHandler != null) {
            prepareMarketHandler.onAddMarket(genesisId, expectedConfigVersion, market);
        }
    }

    /** SBE EngineImpl -> the config's impl name; null for NULL_VAL (validation rejects it). */
    private static String toEngineImplName(com.match.infrastructure.generated.EngineImpl impl) {
        return impl == com.match.infrastructure.generated.EngineImpl.ARRAY
                ? com.match.application.engine.EngineConfigState.IMPL_ARRAY : null;
    }
}
