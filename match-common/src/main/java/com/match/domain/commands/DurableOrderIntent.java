// SPDX-License-Identifier: Apache-2.0
package com.match.domain.commands;

/**
 * Immutable command identity and full payload binding, independent of transport retries.
 *
 * <p>Order-schema v12 adds {@code timeInForce} (0 GTC, 1 IOC, 2 FOK) and
 * {@code expectedOldRemaining} (UPDATE only; a non-zero value on CREATE or CANCEL is refused here,
 * the UPDATE-only rule, so the demuxer counts it as decode poison). A v9..v11 frame carries neither and maps
 * to 0/0.</p>
 *
 * <p>The frame's {@code executeBeforeUs} (the time limit of an immediate order) is deliberately not here. It is not
 * part of the identity: the command id and these 14 fields say what the command is, the limit only says until when
 * its first application may trade. So a repeat with another value is still the same command and gets the first
 * answer, and the ledger, the journal and the snapshot, which carry this intent, cannot carry the limit.</p>
 */
public record DurableOrderIntent(long idHigh, long idLow, long userId, long omsOrderId,
        long oldOrderId, long price, long quantity, long budget, int marketId,
        int kind, int type, int side, int timeInForce, long expectedOldRemaining) implements DurableIntentView {
    public DurableOrderIntent {
        if (!isValid(idHigh, idLow, userId, omsOrderId, oldOrderId, marketId, kind, type, side,
                timeInForce, expectedOldRemaining))
            throw new IllegalArgumentException("Invalid durable command identity");
    }

    /**
     * The base rules every reader enforces (the record 3 echo is reader-valid iff these hold).
     * Static and allocation-free so the behaviour-2 demuxer checks a pooled
     * view without building the record; the constructor uses the same expression.
     */
    public static boolean isValid(long idHigh, long idLow, long userId, long omsOrderId, long oldOrderId,
                                  int marketId, int kind, int type, int side, int timeInForce,
                                  long expectedOldRemaining) {
        return !((idHigh == 0 && idLow == 0) || userId <= 0 || omsOrderId <= 0 || marketId <= 0
                || kind < 0 || kind > 2 || type < 0 || type > 2 || side < 0 || side > 1
                || (kind == 0 ? oldOrderId != 0 : oldOrderId <= 0)
                || timeInForce < 0 || timeInForce > 2 || expectedOldRemaining < 0
                // expectedOldRemaining is an UPDATE-only field.
                || (kind != 2 && expectedOldRemaining != 0));
    }

    /** A behaviour-2 identity is valid. */
    public static final int B2_OK = 0;
    /** {@code idHigh < 1} or {@code idLow < 0}. */
    public static final int B2_INVALID_SIGN = 1;
    /** {@code (idLow & 3) != kind}. */
    public static final int B2_INVALID_KIND_BITS = 2;
    /** {@code omsOrderId != idHigh}. */
    public static final int B2_INVALID_OWNER_ID = 3;

    /**
     * B1, the behaviour-2 identity rules on top of {@link #isValid}: the core mints
     * {@code idHigh = omsOrderId = orderId >= 1} and {@code idLow = attempt << 2 | kind}. Returns
     * {@link #B2_OK} or the first failing cause in this order (sign, kind bits, owner).
     */
    public static int behaviourTwoCause(long idHigh, long idLow, long omsOrderId, int kind) {
        if (idHigh < 1 || idLow < 0) {
            return B2_INVALID_SIGN;
        }
        if ((idLow & 3) != kind) {
            return B2_INVALID_KIND_BITS;
        }
        if (omsOrderId != idHigh) {
            return B2_INVALID_OWNER_ID;
        }
        return B2_OK;
    }

    /**
     * A TIF outside the allow-list (CREATE LIMIT {GTC, IOC, FOK}, CREATE MARKET {GTC,
     * IOC}, CREATE LIMIT_MAKER {GTC}, CANCEL and UPDATE {GTC}).
     */
    public static final int B2_INVALID_TIF = 4;
    /** An UPDATE with {@code expectedOldRemaining == 0}. */
    public static final int B2_INVALID_AMEND_REFERENCE = 5;
    /** An UPDATE with {@code orderType MARKET}. */
    public static final int B2_INVALID_AMEND_TYPE = 6;
    /** A MARKET CREATE without a worst price: {@code price} is its bound and must be above 0. */
    public static final int B2_INVALID_MARKET_PRICE = 7;
    /** An {@code executeBeforeUs} that {@link #validExecuteBefore} refuses. */
    public static final int B2_INVALID_EXECUTE_BEFORE = 8;

    /**
     * An immediate order never rests: a CREATE of a MARKET order (its only timeInForce values are GTC and IOC, and
     * neither rests) or of a LIMIT order with IOC or FOK.
     */
    public static boolean isImmediate(int kind, int type, int timeInForce) {
        return kind == 0 && (type == 1 || (type == 0 && timeInForce != 0));
    }

    /** 0 (no limit) on every command; above 0 only on an immediate order; never negative. */
    public static boolean validExecuteBefore(int kind, int type, int timeInForce, long executeBeforeUs) {
        return executeBeforeUs == 0 || (executeBeforeUs > 0 && isImmediate(kind, type, timeInForce));
    }

    /**
     * The identity causes of {@link #behaviourTwoCause(long, long, long, int)}, then
     * the five other causes in this order: TIF, amend reference, amend type, market price, time limit. These are engine rules
     * (B1, an INVALID outcome), not reader rules: {@link #isValid} (the reader rule) stays wider, so a frame
     * carrying any of these combinations still decodes and is journaled INVALID rather than dropped as poison.
     */
    public static int behaviourTwoCause(long idHigh, long idLow, long omsOrderId, int kind, int type,
                                        int timeInForce, long expectedOldRemaining, long price,
                                        long executeBeforeUs) {
        final int s4 = behaviourTwoCause(idHigh, idLow, omsOrderId, kind);
        if (s4 != B2_OK) {
            return s4;
        }
        if ((timeInForce != 0 && kind != 0) || (type == 2 && timeInForce != 0) || (type == 1 && timeInForce == 2)) {
            return B2_INVALID_TIF;
        }
        if (kind == 2 && expectedOldRemaining == 0) {
            return B2_INVALID_AMEND_REFERENCE;
        }
        if (kind == 2 && type == 1) {
            return B2_INVALID_AMEND_TYPE;
        }
        if (kind == 0 && type == 1 && price <= 0) {
            return B2_INVALID_MARKET_PRICE;
        }
        if (!validExecuteBefore(kind, type, timeInForce, executeBeforeUs)) {
            return B2_INVALID_EXECUTE_BEFORE;
        }
        return B2_OK;
    }

    /** A pre-v12 intent: {@code timeInForce} GTC (0), {@code expectedOldRemaining} 0. */
    public DurableOrderIntent(long idHigh, long idLow, long userId, long omsOrderId,
            long oldOrderId, long price, long quantity, long budget, int marketId,
            int kind, int type, int side) {
        this(idHigh, idLow, userId, omsOrderId, oldOrderId, price, quantity, budget, marketId,
                kind, type, side, 0, 0L);
    }

    public java.util.UUID id() { return new java.util.UUID(idHigh, idLow); }
}
