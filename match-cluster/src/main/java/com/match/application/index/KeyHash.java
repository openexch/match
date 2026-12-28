// SPDX-License-Identifier: Apache-2.0
package com.match.application.index;

import java.security.SecureRandom;

/**
 * The bucket hash of {@link SteadyIndex}. A command id is chosen by whoever sends the command, so the hash is keyed:
 * SipHash-1-3 under a secret drawn once per process. Without the secret nobody can choose ids that meet in one bucket.
 *
 * <p>Ids come from counters, so the ids of a table are mostly neighbours. The secret hash is therefore the one of a block of
 * {@link #BLOCK} ids, and an id takes its place in the block by its low bits: neighbours stand in buckets next to each
 * other, sixteen to a cache line, and never meet. Two ids of different blocks meet as two hashes do. Without this every
 * order would read its buckets from memory, not from the cache.</p>
 *
 * <p>Members have different secrets. A hash decides where a row sits and how long a lookup takes, and nothing else:
 * whatever lists an index sorts it first.</p>
 */
public final class KeyHash {

    private static final int BLOCK_BITS = 10;
    private static final int BLOCK = 1 << BLOCK_BITS;

    private static final long K0;
    private static final long K1;

    static {
        final SecureRandom random = new SecureRandom();
        K0 = random.nextLong();
        K1 = random.nextLong();
    }

    private KeyHash() {
    }

    public static int hash(final long a) {
        return hash(a, 0L);
    }

    /** @param a the word that counts up from id to id */
    public static int hash(final long a, final long b) {
        return sipHash(a >> BLOCK_BITS, b) ^ ((int) a & (BLOCK - 1));
    }

    /** SipHash-1-3 of exactly two words (no length block: every message has the same length), folded to 32 bits. */
    private static int sipHash(final long a, final long b) {
        long v0 = K0 ^ 0x736f6d6570736575L;
        long v1 = K1 ^ 0x646f72616e646f6dL;
        long v2 = K0 ^ 0x6c7967656e657261L;
        long v3 = K1 ^ 0x7465646279746573L ^ a;
        // The rounds are written out: in a loop the compiled code keeps its counter and branches.
        v0 += v1;
        v1 = Long.rotateLeft(v1, 13) ^ v0;
        v0 = Long.rotateLeft(v0, 32);
        v2 += v3;
        v3 = Long.rotateLeft(v3, 16) ^ v2;
        v0 += v3;
        v3 = Long.rotateLeft(v3, 21) ^ v0;
        v2 += v1;
        v1 = Long.rotateLeft(v1, 17) ^ v2;
        v2 = Long.rotateLeft(v2, 32);
        v0 ^= a;
        v3 ^= b;
        v0 += v1;
        v1 = Long.rotateLeft(v1, 13) ^ v0;
        v0 = Long.rotateLeft(v0, 32);
        v2 += v3;
        v3 = Long.rotateLeft(v3, 16) ^ v2;
        v0 += v3;
        v3 = Long.rotateLeft(v3, 21) ^ v0;
        v2 += v1;
        v1 = Long.rotateLeft(v1, 17) ^ v2;
        v2 = Long.rotateLeft(v2, 32);
        v0 ^= b;
        v2 ^= 0xff;
        v0 += v1;
        v1 = Long.rotateLeft(v1, 13) ^ v0;
        v0 = Long.rotateLeft(v0, 32);
        v2 += v3;
        v3 = Long.rotateLeft(v3, 16) ^ v2;
        v0 += v3;
        v3 = Long.rotateLeft(v3, 21) ^ v0;
        v2 += v1;
        v1 = Long.rotateLeft(v1, 17) ^ v2;
        v2 = Long.rotateLeft(v2, 32);

        v0 += v1;
        v1 = Long.rotateLeft(v1, 13) ^ v0;
        v0 = Long.rotateLeft(v0, 32);
        v2 += v3;
        v3 = Long.rotateLeft(v3, 16) ^ v2;
        v0 += v3;
        v3 = Long.rotateLeft(v3, 21) ^ v0;
        v2 += v1;
        v1 = Long.rotateLeft(v1, 17) ^ v2;
        v2 = Long.rotateLeft(v2, 32);

        v0 += v1;
        v1 = Long.rotateLeft(v1, 13) ^ v0;
        v0 = Long.rotateLeft(v0, 32);
        v2 += v3;
        v3 = Long.rotateLeft(v3, 16) ^ v2;
        v0 += v3;
        v3 = Long.rotateLeft(v3, 21) ^ v0;
        v2 += v1;
        v1 = Long.rotateLeft(v1, 17) ^ v2;
        v2 = Long.rotateLeft(v2, 32);
        final long h = v0 ^ v1 ^ v2 ^ v3;
        return (int) (h ^ (h >>> 32));
    }
}
