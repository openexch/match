// SPDX-License-Identifier: Apache-2.0
package com.match.application.engine;

import com.match.application.index.KeyHash;
import com.match.application.index.SteadyIndex;
import com.match.application.index.SteadyLongMap;
import com.match.application.index.SteadyRanges;
import com.match.domain.commands.DurableCommandOutcome;
import com.match.domain.commands.DurableIntentView;
import com.match.domain.commands.DurableOrderIntent;
import com.match.domain.commands.DurableOutcomeView;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import java.util.Arrays;

/**
 * The behaviour-2 durable command ledger. Bounded by the
 * recorded {@code commandLedgerCapacity} C and emptied only by committed {@code ReleaseCommandIds}
 * entries: {@code UP_TO} floors and {@code ORDER} tombstones. Never evicts, never times out, never
 * shrinks under capacity pressure (retention principles 2 and 4).
 *
 * <p>Replicated state (snapshotted): the inflight outcomes keyed by
 * {@code (idHigh, idLow)}, the per-idHigh {@code UP_TO} floors and the sorted, disjoint, merged
 * tombstone ranges. Node-local and derived (never serialized): the slab layout, the index by
 * {@code (idHigh, idLow)}, the index by idHigh with the entry chain of each, and the gauges.</p>
 *
 * <p>Memory: the constructor allocates and touches slots and tombstone ranges for min(C, {@link #READY_ENTRIES}) entries and
 * both indexes for min(C, {@link #READY_ROWS}), so below the first nothing here allocates and below the second no index
 * grows. C itself may be recorded as high as 2^31 - 1, so a larger ledger takes the rest as the inflight entries come: a
 * page of {@link #PAGE_ENTRIES} slots at a time, and two buckets of each index per entry ({@link SteadyIndex}). No command
 * copies or rehashes the ledger. The floors grow the same way; no capacity bounds their number. The tombstone ranges are a
 * tree of small nodes ({@link SteadyRanges}): a release writes a few of them however many ranges there are. Snapshot write
 * and read allocate (sorting), which is outside the guarantee.</p>
 *
 * <p>Single-threaded (cluster service thread); the three gauges are volatile for the scraper.</p>
 */
public final class DurableCommandLedgerV2 {

    /** Snapshot block marker (4 is reserved for this block). */
    public static final byte MARKER = 4;
    /** The only block version. */
    public static final int BLOCK_VERSION = 2;
    /** marker 1 + blockVersion 4 + capacity 4 + three counts 12. */
    public static final int HEADER_BYTES = 21;
    /** 12 longs + 9 ints. */
    public static final int ENTRY_BYTES = 12 * 8 + 9 * 4;
    /** Floor and range pairs: two longs. */
    public static final int PAIR_BYTES = 16;

    /** Release scopes and results (wire values of ReleaseScope / ReleaseResult). */
    public static final int SCOPE_UP_TO = 0, SCOPE_ORDER = 1;
    public static final int RELEASE_APPLIED = 0, RELEASE_NOOP = 1, RELEASE_LEG_LIVE = 2;

    /** Entries the constructor allocates slots for, or C when that is less. */
    static final int READY_ENTRIES = 1 << 17;
    /** The same for the two indexes, which cost a fifth of a slot and, unlike it, work to grow. */
    static final int READY_ROWS = 1 << 20;
    private static final int PAGE_BITS = 8;
    static final int PAGE_ENTRIES = 1 << PAGE_BITS;
    private static final int PAGE_MASK = PAGE_ENTRIES - 1;
    private static final int DIR_BITS = 10;
    private static final int DIRECTORY = 1 << DIR_BITS;
    private static final int DIRECTORIES = 1 << (31 - DIR_BITS - PAGE_BITS);
    private static final int LONGS = 12;
    private static final int INTS = 9;
    private static final int SLOT_BYTES = LONGS * Long.BYTES + (INTS + 1) * Integer.BYTES;
    private static final int L_ID_HIGH = 0, L_ID_LOW = 1, L_USER = 2, L_OMS = 3, L_OLD = 4, L_PRICE = 5,
            L_QTY = 6, L_BUDGET = 7, L_EOR = 8, L_APPLIED = 9, L_TS = 10, L_ORDER = 11;
    private static final int I_MARKET = 0, I_KIND = 1, I_TYPE = 2, I_SIDE = 3, I_TIF = 4, I_STATUS = 5,
            I_REASON = 6, I_OLD_CANCELLED = 7, I_RESULT = 8;
    /** Per-idHigh chain while live, free list while free; not serialized. */
    private static final int I_NEXT = 9;
    /** I_RESULT of a free slot. */
    private static final int FREE = -1;
    private static final int NIL = -1;

    private final int capacity;

    // ---- slab (derived layout) ----
    /** {@link #PAGE_ENTRIES} slots. */
    private static final class Page {
        private final long[] longs = new long[PAGE_ENTRIES * LONGS];
        private final int[] ints = new int[PAGE_ENTRIES * (INTS + 1)];
    }

    private final Page[][] pages = new Page[DIRECTORIES][];
    private int slabCapacity;
    private int freeHead = NIL;
    private int highWater;

    // ---- node-local indexes; the row of a slot is slot + 1 ----
    private final SteadyIndex byId;
    /** One row per idHigh that has an entry: the first slot of its chain. */
    private final SteadyIndex byHigh;
    /** The last id hashed. */
    private long hashedHigh;
    private long hashedLow;
    private int hashedHash = KeyHash.hash(0, 0);

    // ---- replicated: floors and tombstone ranges ----
    private final SteadyLongMap floors = new SteadyLongMap(-1L);
    private final SteadyRanges released;

    // ---- gauges (scraper) ----
    private volatile int gaugeSize;
    private volatile int gaugeFloors;
    private volatile int gaugeRanges;

    public DurableCommandLedgerV2(final int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("commandLedgerCapacity must be >= 1, got " + capacity);
        }
        this.capacity = capacity;
        final int ready = Math.min(READY_ENTRIES, capacity);
        while (slabCapacity < ready) {
            addPage();
        }
        final int rows = Math.min(READY_ROWS, capacity);
        byId = new SteadyIndex(rows);
        byHigh = new SteadyIndex(rows);
        released = new SteadyRanges(ready);
    }

    /**
     * Heap bytes of a ledger with {@code capacity} entries: its slots and directories and, as every order has an idHigh of its
     * own, as many rows in both indexes and a tombstone range beside each. Ids that are never sent can part more ranges
     * than that. An array added above belongs here too.
     */
    public static long heapBytes(final long capacity) {
        return heapBytes(capacity, capacity);
    }

    /** What the constructor allocates of it, so what an empty ledger holds already. */
    public static long readyHeapBytes(final long capacity) {
        return heapBytes(Math.min(READY_ENTRIES, capacity), Math.min(READY_ROWS, capacity));
    }

    private static long heapBytes(final long slots, final long rows) {
        final long pages = (slots + PAGE_MASK) / PAGE_ENTRIES;
        return pages * PAGE_ENTRIES * SLOT_BYTES
                + 2 * SteadyIndex.heapBytes((int) Math.min(READY_ROWS, rows), rows)
                + SteadyRanges.heapBytes(slots)
                + (DIRECTORIES + (pages / DIRECTORY + 1) * DIRECTORY) * Long.BYTES;
    }

    private void addPage() {
        final int page = slabCapacity >>> PAGE_BITS;
        Page[] dir = pages[page >>> DIR_BITS];
        if (dir == null) {
            dir = pages[page >>> DIR_BITS] = new Page[DIRECTORY];
        }
        dir[page & (DIRECTORY - 1)] = new Page();
        slabCapacity += PAGE_ENTRIES;
    }

    private Page page(final int s) {
        return pages[s >>> (PAGE_BITS + DIR_BITS)][(s >>> PAGE_BITS) & (DIRECTORY - 1)];
    }

    /** Where the longs of slot {@code s} begin in its page. */
    private static int longBase(final int s) {
        return (s & PAGE_MASK) * LONGS;
    }

    private static int intBase(final int s) {
        return (s & PAGE_MASK) * (INTS + 1);
    }

    private int nextInChain(final int s) {
        return page(s).ints[intBase(s) + I_NEXT];
    }

    private void setNextInChain(final int s, final int next) {
        page(s).ints[intBase(s) + I_NEXT] = next;
    }

    /** The recorded capacity C. */
    public int capacity() {
        return capacity;
    }

    /**
     * The total-size high-water mark for retaining business-level rejections. At least half of C
     * remains available to commands that resolve to a configured market and, for CANCEL / UPDATE,
     * a live owned leg. A capacity of one retains no such rejection.
     */
    public int rejectionRetentionLimit() {
        return capacity / 2;
    }

    /** Inflight entry count (record 3/4 {@code ledgerSize}). */
    public int size() {
        return byId.size();
    }

    /** Tombstone range count (record 4 {@code tombstoneRanges}). */
    public int rangeCount() {
        return released.size();
    }

    /** Floor count. */
    public int floorCount() {
        return floors.size();
    }

    /** Scraper reads (volatile). */
    public int gaugeSize() { return gaugeSize; }
    public int gaugeFloors() { return gaugeFloors; }
    public int gaugeRanges() { return gaugeRanges; }

    private void publishGauges() {
        gaugeSize = byId.size();
        gaugeFloors = floors.size();
        gaugeRanges = released.size();
    }

    // ==================== lookups ====================

    /** The slot of {@code (h, l)}, or -1. */
    public int find(final long h, final long l) {
        return find(h, l, hash(h, l));
    }

    /** One command asks for the same id twice: whether it is known, and when it is recorded. */
    private int hash(final long h, final long l) {
        if (h != hashedHigh || l != hashedLow) {
            hashedHash = KeyHash.hash(h, l);
            hashedHigh = h;
            hashedLow = l;
        }
        return hashedHash;
    }

    private int find(final long h, final long l, final int hash) {
        int row = byId.first(hash);
        while (row != 0) {
            final long[] longs = page(row - 1).longs;
            final int lb = longBase(row - 1);
            if (longs[lb + L_ID_HIGH] == h && longs[lb + L_ID_LOW] == l) {
                break;
            }
            row = byId.next(row, hash);
        }
        return row - 1; // NIL when there is no row
    }

    /** The first slot of the chain of {@code h}, or -1. */
    private int chainHead(final long h, final int hash) {
        int row = byHigh.first(hash);
        while (row != 0 && page(row - 1).longs[longBase(row - 1) + L_ID_HIGH] != h) {
            row = byHigh.next(row, hash);
        }
        return row - 1; // NIL when there is no row
    }

    /** True iff {@code h} lies in a tombstone range. O(1) above the top range, else O(log R). */
    public boolean tombstoned(final long h) {
        return released.contains(h);
    }

    /** The {@code UP_TO} floor of {@code h}, or -1 when none (floors are {@code >= 0}). */
    public long floor(final long h) {
        return floors.get(h);
    }

    /** B2: {@code h} tombstoned, or a floor exists and {@code l <= floor[h]}. */
    public boolean covered(final long h, final long l) {
        if (tombstoned(h)) {
            return true;
        }
        final long f = floors.get(h);
        return f >= 0 && l <= f;
    }

    /**
     * B3: all 14 intent fields of slot {@code s} equal {@code c}'s. The time limit of an immediate order
     * ({@code executeBeforeUs}) is not one of them and is not stored: it decided the first application only, so a
     * repeat with another limit is the same command and gets the stored answer, not CONFLICT.
     */
    public boolean sameIntent(final int s, final DurableIntentView c) {
        final Page page = page(s);
        final long[] longs = page.longs;
        final int[] ints = page.ints;
        final int lb = longBase(s), ib = intBase(s);
        return longs[lb + L_ID_HIGH] == c.idHigh() && longs[lb + L_ID_LOW] == c.idLow()
                && longs[lb + L_USER] == c.userId() && longs[lb + L_OMS] == c.omsOrderId()
                && longs[lb + L_OLD] == c.oldOrderId() && longs[lb + L_PRICE] == c.price()
                && longs[lb + L_QTY] == c.quantity() && longs[lb + L_BUDGET] == c.budget()
                && longs[lb + L_EOR] == c.expectedOldRemaining()
                && ints[ib + I_MARKET] == c.marketId() && ints[ib + I_KIND] == c.kind()
                && ints[ib + I_TYPE] == c.type() && ints[ib + I_SIDE] == c.side()
                && ints[ib + I_TIF] == c.timeInForce();
    }

    /** The recorded result code of slot {@code s}. */
    public int result(final int s) {
        return page(s).ints[intBase(s) + I_RESULT];
    }

    /** A record copy of slot {@code s} (allocates; tests and the record-returning test entry only). */
    public DurableCommandOutcome outcomeAt(final int s) {
        final Page page = page(s);
        final long[] longs = page.longs;
        final int[] ints = page.ints;
        final int lb = longBase(s), ib = intBase(s);
        return new DurableCommandOutcome(new DurableOrderIntent(longs[lb + L_ID_HIGH], longs[lb + L_ID_LOW],
                longs[lb + L_USER], longs[lb + L_OMS], longs[lb + L_OLD], longs[lb + L_PRICE], longs[lb + L_QTY],
                longs[lb + L_BUDGET], ints[ib + I_MARKET], ints[ib + I_KIND], ints[ib + I_TYPE], ints[ib + I_SIDE],
                ints[ib + I_TIF], longs[lb + L_EOR]), longs[lb + L_APPLIED], longs[lb + L_TS], longs[lb + L_ORDER],
                ints[ib + I_STATUS], ints[ib + I_REASON], ints[ib + I_OLD_CANCELLED] == 1, ints[ib + I_RESULT]);
    }

    /** The recorded outcome of {@code (h, l)}, or null (allocates; tests). */
    public DurableCommandOutcome get(final long h, final long l) {
        final int s = find(h, l);
        return s < 0 ? null : outcomeAt(s);
    }

    // ==================== record (B5-B7) ====================

    /**
     * Record a canonical outcome (results 0, 1, 4, 5, 6). The caller checked B2-B4: the key is new,
     * not covered, and {@code size < C}. An entry is never replaced.
     */
    public void record(final DurableOutcomeView o) {
        final int r = o.result();
        if (r != 0 && r != 1 && r != 4 && r != 5 && r != 6) {
            throw new IllegalArgumentException("ledger v2 records results 0, 1, 4, 5, 6 only, got " + r);
        }
        if (size() >= capacity) {
            throw new IllegalStateException("ledger v2 full: size " + size() + " >= capacity " + capacity);
        }
        final int hash = hash(o.idHigh(), o.idLow());
        if (find(o.idHigh(), o.idLow(), hash) >= 0) {
            throw new IllegalStateException("ledger v2 entry (" + o.idHigh() + ", " + o.idLow() + ") already recorded");
        }
        if (covered(o.idHigh(), o.idLow())) {
            throw new IllegalStateException("ledger v2 entry (" + o.idHigh() + ", " + o.idLow() + ") is released");
        }
        final int s = allocateSlot();
        final Page page = page(s);
        final long[] longs = page.longs;
        final int[] ints = page.ints;
        final int lb = longBase(s), ib = intBase(s);
        longs[lb + L_ID_HIGH] = o.idHigh();
        longs[lb + L_ID_LOW] = o.idLow();
        longs[lb + L_USER] = o.userId();
        longs[lb + L_OMS] = o.omsOrderId();
        longs[lb + L_OLD] = o.oldOrderId();
        longs[lb + L_PRICE] = o.price();
        longs[lb + L_QTY] = o.quantity();
        longs[lb + L_BUDGET] = o.budget();
        longs[lb + L_EOR] = o.expectedOldRemaining();
        longs[lb + L_APPLIED] = o.appliedPosition();
        longs[lb + L_TS] = o.timestamp();
        longs[lb + L_ORDER] = o.orderId();
        ints[ib + I_MARKET] = o.marketId();
        ints[ib + I_KIND] = o.kind();
        ints[ib + I_TYPE] = o.type();
        ints[ib + I_SIDE] = o.side();
        ints[ib + I_TIF] = o.timeInForce();
        ints[ib + I_STATUS] = o.status();
        ints[ib + I_REASON] = o.reason();
        ints[ib + I_OLD_CANCELLED] = o.oldCancelled() ? 1 : 0;
        ints[ib + I_RESULT] = r;
        link(s, o.idHigh(), hash);
        publishGauges();
    }

    private int allocateSlot() {
        if (freeHead != NIL) {
            final int s = freeHead;
            freeHead = nextInChain(s);
            return s;
        }
        if (highWater == slabCapacity) {
            addPage();
        }
        return highWater++;
    }

    /** Index slot {@code s}, whose fields are written. A later entry of an idHigh stands second in its chain. */
    private void link(final int s, final long h, final int hash) {
        byId.insert(s + 1, hash);
        final int highHash = KeyHash.hash(h);
        final int head = chainHead(h, highHash);
        if (head == NIL) {
            setNextInChain(s, NIL);
            byHigh.insert(s + 1, highHash);
        } else {
            setNextInChain(s, nextInChain(head));
            setNextInChain(head, s);
        }
    }

    private void free(final int s) {
        byId.remove(s + 1);
        page(s).ints[intBase(s) + I_RESULT] = FREE;
        setNextInChain(s, freeHead);
        freeHead = s;
    }

    // ==================== release (4.2) ====================

    /**
     * {@code UP_TO(h, f)}: NOOP (returns -1) when h is tombstoned or {@code f <= floor[h]}; else
     * removes every inflight {@code (h, l <= f)}, sets {@code floor[h] = f} and returns the removed
     * count (APPLIED, possibly 0). Walks the chain of h only.
     */
    public int releaseUpTo(final long h, final long f) {
        if (tombstoned(h)) {
            return -1;
        }
        final long current = floors.get(h);
        if (current >= 0 && f <= current) {
            return -1;
        }
        int removed = 0;
        int prev = NIL;
        final int hash = KeyHash.hash(h);
        int s = chainHead(h, hash);
        while (s != NIL) {
            final int next = nextInChain(s);
            if (page(s).longs[longBase(s) + L_ID_LOW] <= f) {
                if (prev == NIL) {
                    byHigh.remove(s + 1);
                    if (next != NIL) {
                        byHigh.insert(next + 1, hash);
                    }
                } else {
                    setNextInChain(prev, next);
                }
                free(s);
                removed++;
            } else {
                prev = s;
            }
            s = next;
        }
        floors.put(h, f);
        publishGauges();
        return removed;
    }

    /**
     * {@code ORDER(h)} once the caller checked h is not tombstoned and no leg names it: removes every
     * inflight entry of h, drops its floor, tombstones h (merging). Returns the removed count.
     */
    public int releaseOrder(final long h) {
        if (tombstoned(h)) {
            throw new IllegalStateException("ORDER(" + h + ") on a tombstoned idHigh: the caller decides NOOP");
        }
        final int removed = removeAll(h);
        floors.remove(h);
        released.add(h);
        publishGauges();
        return removed;
    }

    private int removeAll(final long h) {
        int removed = 0;
        int s = chainHead(h, KeyHash.hash(h));
        if (s != NIL) {
            byHigh.remove(s + 1);
        }
        while (s != NIL) {
            final int next = nextInChain(s);
            free(s);
            removed++;
            s = next;
        }
        return removed;
    }

    /**
     * TEST SEAM ONLY ({@code releasedCreateDuplicateIsRefusedNotReapplied} negative
     * control): drop every inflight entry of {@code h} WITHOUT a floor or a tombstone, i.e. the
     * broken release the tombstone exists to prevent. Package-private; never called by main code.
     */
    int forgetWithoutTombstoneForTest(final long h) {
        final int removed = removeAll(h);
        publishGauges();
        return removed;
    }

    /** The ranges as {@code [lo0, hi0, lo1, hi1, ...]} (allocates; tests and diagnostics). */
    public long[] ranges() {
        final UnsafeBuffer b = new UnsafeBuffer(new byte[PAIR_BYTES * released.size()]);
        released.write(b, 0);
        final long[] out = new long[2 * released.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = b.getLong(i * Long.BYTES);
        }
        return out;
    }

    // ==================== snapshot (7.2, 7.3) ====================

    private int[] sortedSlots() {
        final Integer[] slots = new Integer[size()];
        int k = 0;
        for (int s = 0; s < highWater; s++) {
            if (result(s) != FREE) {
                slots[k++] = s;
            }
        }
        Arrays.sort(slots, (a, b) -> {
            final long[] la = page(a).longs, lb = page(b).longs;
            final int ia = longBase(a), ib = longBase(b);
            final int c = Long.compare(la[ia + L_ID_HIGH], lb[ib + L_ID_HIGH]);
            return c != 0 ? c : Long.compare(la[ia + L_ID_LOW], lb[ib + L_ID_LOW]);
        });
        final int[] out = new int[slots.length];
        for (int i = 0; i < out.length; i++) {
            out[i] = slots[i];
        }
        return out;
    }

    /** Bytes of the block {@link #write} produces. */
    public long encodedLength() {
        return HEADER_BYTES + (long) ENTRY_BYTES * size() + (long) PAIR_BYTES * floors.size()
                + (long) PAIR_BYTES * released.size();
    }

    /** Write the marker-4 block at {@code p} (native byte order, as the codec); returns the end. */
    public int write(final MutableDirectBuffer b, int p) {
        b.putByte(p, MARKER);
        p += 1;
        b.putInt(p, BLOCK_VERSION);
        p += 4;
        b.putInt(p, capacity);
        p += 4;
        b.putInt(p, size());
        p += 4;
        b.putInt(p, floors.size());
        p += 4;
        b.putInt(p, released.size());
        p += 4;
        for (final int s : sortedSlots()) {
            final Page page = page(s);
            final long[] longs = page.longs;
            final int[] ints = page.ints;
            final int lb = longBase(s), ib = intBase(s);
            for (int j = 0; j < LONGS; j++) {
                b.putLong(p, longs[lb + j]);
                p += 8;
            }
            for (int j = 0; j < INTS; j++) {
                b.putInt(p, ints[ib + j]);
                p += 4;
            }
        }
        for (final long h : floors.sortedKeys()) {
            b.putLong(p, h);
            p += 8;
            b.putLong(p, floors.get(h));
            p += 8;
        }
        return released.write(b, p);
    }

    private static IllegalStateException corrupt(final String rule, final String detail) {
        return new IllegalStateException("[SNAPSHOT] ledger v2 " + rule + ": " + detail + " (corrupt snapshot)");
    }

    /**
     * Read and validate a marker-4 block (reader rules R1-R10) that must end exactly at
     * {@code end}. Returns the restored ledger; throws {@link IllegalStateException} naming the rule.
     */
    public static DurableCommandLedgerV2 read(final DirectBuffer b, int p, final int end, final long recordedCapacity) {
        if (end - p < 1 || b.getByte(p) != MARKER) {
            throw corrupt("R1", "marker 4 must follow the identity block, found "
                    + (end - p < 1 ? "the payload end" : "byte " + b.getByte(p)));
        }
        if (end - p < HEADER_BYTES) {
            throw corrupt("R5", "truncated header: " + (end - p) + " of " + HEADER_BYTES + " bytes");
        }
        p += 1;
        final int blockVersion = b.getInt(p);
        p += 4;
        if (blockVersion != BLOCK_VERSION) {
            throw corrupt("R2", "blockVersion " + blockVersion + " != " + BLOCK_VERSION);
        }
        final int capacity = b.getInt(p);
        p += 4;
        if (capacity != recordedCapacity) {
            throw corrupt("R3", "capacity " + capacity + " != recorded commandLedgerCapacity " + recordedCapacity);
        }
        final int nInflight = b.getInt(p);
        p += 4;
        final int nFloor = b.getInt(p);
        p += 4;
        final int nRanges = b.getInt(p);
        p += 4;
        if (nInflight < 0 || nFloor < 0 || nRanges < 0) {
            throw corrupt("R4", "negative count (" + nInflight + ", " + nFloor + ", " + nRanges + ")");
        }
        if (nInflight > capacity) {
            throw corrupt("R4", "nInflight " + nInflight + " > capacity " + capacity);
        }
        final long expected = (long) ENTRY_BYTES * nInflight + (long) PAIR_BYTES * nFloor + (long) PAIR_BYTES * nRanges;
        if (expected != (long) end - p) {
            throw corrupt("R5", "block body is " + ((long) end - p) + " bytes, the counts need " + expected);
        }
        final DurableCommandLedgerV2 ledger = new DurableCommandLedgerV2(capacity);
        final long[] l = new long[LONGS];
        final int[] z = new int[INTS];
        long prevHigh = 0, prevLow = 0;
        final long[] entryHigh = new long[nInflight];
        final long[] entryLow = new long[nInflight];
        for (int i = 0; i < nInflight; i++) {
            for (int j = 0; j < LONGS; j++) {
                l[j] = b.getLong(p);
                p += 8;
            }
            for (int j = 0; j < INTS; j++) {
                z[j] = b.getInt(p);
                p += 4;
            }
            if (i > 0) {
                final int c = l[L_ID_HIGH] != prevHigh ? Long.compare(l[L_ID_HIGH], prevHigh)
                        : Long.compare(l[L_ID_LOW], prevLow);
                if (c <= 0) {
                    throw corrupt("R6", "inflight not strictly ascending at entry " + i);
                }
            }
            prevHigh = l[L_ID_HIGH];
            prevLow = l[L_ID_LOW];
            final String bad = invalidEntry(l, z);
            if (bad != null) {
                throw corrupt("R7", "entry " + i + " (" + l[L_ID_HIGH] + ", " + l[L_ID_LOW] + "): " + bad);
            }
            entryHigh[i] = l[L_ID_HIGH];
            entryLow[i] = l[L_ID_LOW];
            ledger.recordRaw(l, z);
        }
        long prevFloor = 0;
        for (int i = 0; i < nFloor; i++) {
            final long h = b.getLong(p);
            p += 8;
            final long f = b.getLong(p);
            p += 8;
            if (h < 1 || f < 0) {
                throw corrupt("R9", "floor " + i + " (" + h + ", " + f + ") out of range");
            }
            if (i > 0 && h <= prevFloor) {
                throw corrupt("R9", "floors not strictly ascending at " + i);
            }
            prevFloor = h;
            ledger.floors.put(h, f);
        }
        long prevHi = 0;
        for (int i = 0; i < nRanges; i++) {
            final long lo = b.getLong(p);
            p += 8;
            final long hi = b.getLong(p);
            p += 8;
            if (lo < 1 || lo > hi) {
                throw corrupt("R10", "range " + i + " [" + lo + ", " + hi + "] out of order");
            }
            if (i > 0 && !(prevHi != Long.MAX_VALUE && prevHi + 1 < lo)) {
                throw corrupt("R10", "range " + i + " [" + lo + ", " + hi + "] overlaps or touches the previous one");
            }
            prevHi = hi;
            ledger.released.append(lo, hi);
        }
        for (final long h : ledger.floors.sortedKeys()) {
            if (ledger.tombstoned(h)) {
                throw corrupt("R9", "floor on tombstoned idHigh " + h);
            }
        }
        for (int i = 0; i < nInflight; i++) {
            if (ledger.covered(entryHigh[i], entryLow[i])) {
                throw corrupt("R8", "entry (" + entryHigh[i] + ", " + entryLow[i] + ") is covered by "
                        + (ledger.tombstoned(entryHigh[i]) ? "a tombstone" : "its floor"));
            }
        }
        ledger.publishGauges();
        return ledger;
    }

    /** R7: the intent rules plus B1, and the writer's outcome shapes. null when valid. */
    private static String invalidEntry(final long[] l, final int[] z) {
        if (!DurableOrderIntent.isValid(l[L_ID_HIGH], l[L_ID_LOW], l[L_USER], l[L_OMS], l[L_OLD], z[I_MARKET],
                z[I_KIND], z[I_TYPE], z[I_SIDE], z[I_TIF], l[L_EOR])) {
            return "intent rules";
        }
        if (DurableOrderIntent.behaviourTwoCause(l[L_ID_HIGH], l[L_ID_LOW], l[L_OMS], z[I_KIND]) != DurableOrderIntent.B2_OK) {
            return "behaviour-2 identity (B1)";
        }
        final int result = z[I_RESULT];
        final int status = z[I_STATUS];
        final long orderId = l[L_ORDER];
        if (result != 0 && result != 1 && result != 4 && result != 5 && result != 6) {
            return "result " + result;
        }
        if (status < -1 || status > 4) {
            return "status " + status;
        }
        if (z[I_REASON] < 0) {
            return "reason " + z[I_REASON];
        }
        if (z[I_OLD_CANCELLED] < 0 || z[I_OLD_CANCELLED] > 1) {
            return "oldCancelled " + z[I_OLD_CANCELLED];
        }
        if (z[I_OLD_CANCELLED] == 1 && z[I_KIND] != 2) {
            return "oldCancelled on kind " + z[I_KIND];
        }
        if (l[L_APPLIED] < 0 || l[L_TS] < 0 || orderId < 0) {
            return "negative appliedPosition/timestamp/orderId";
        }
        if (result == 0 && !(orderId > 0 && status >= 0 && status <= 3)) {
            return "APPLIED needs orderId > 0 and status 0..3";
        }
        if ((result == 1) != (status == 4)) {
            return "REJECTED iff status 4";
        }
        if (result == 1 && orderId <= 0) {
            return "REJECTED needs orderId > 0";
        }
        if (result >= 4 && !(orderId == 0 && status == -1)) {
            return "rejection shape needs orderId 0 and status -1";
        }
        return null;
    }

    private void recordRaw(final long[] l, final int[] z) {
        if (size() >= capacity) {
            throw corrupt("R4", "more entries than capacity");
        }
        final int s = allocateSlot();
        System.arraycopy(l, 0, page(s).longs, longBase(s), LONGS);
        System.arraycopy(z, 0, page(s).ints, intBase(s), INTS);
        link(s, l[L_ID_HIGH], KeyHash.hash(l[L_ID_HIGH], l[L_ID_LOW]));
    }
}
