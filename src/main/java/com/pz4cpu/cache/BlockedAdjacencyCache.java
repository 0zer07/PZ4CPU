package com.pz4cpu.cache;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Bounded, zero-GC, generation-tagged cache for {@code IsoGridSquare.isBlockedTo(neighbor)}
 * across the 8 surrounding horizontal directions (indices 0..7 in {@code getSurroundingSquares()}).
 *
 * Memory footprint: fixed 16,384 slots x 16 bytes = 256 KB total (zero heap allocation after init).
 * Invalidation: O(1) frame generation bump at the start of each simulation tick so opened/closed
 * doors, smashed windows, or destroyed walls are ALWAYS reflected on the very next frame.
 * Thread safety: lock-free CAS on packed 64-bit value (generation + 8-bit validMask + 8-bit blockedMask).
 */
public final class BlockedAdjacencyCache {

    // 16384 slots -> 256 KB total, power-of-2 bitmask indexing
    private static final int CAPACITY = 1 << 14;
    private static final int MASK = CAPACITY - 1;

    // keys[slot] stores packed (x, y, z) coordinate key for the current entry
    // values[slot] stores packed: [bits 63..16 = generation (48 bits)] [bits 15..8 = validMask] [bits 7..0 = blockedMask]
    private final AtomicLongArray keys = new AtomicLongArray(CAPACITY);
    private final AtomicLongArray values = new AtomicLongArray(CAPACITY);

    private volatile long currentGeneration = 1L;
    private final AtomicLong hits = new AtomicLong(0L);
    private final AtomicLong misses = new AtomicLong(0L);

    /**
     * O(1) full invalidation at frame boundary. Never clears arrays or allocates memory.
     */
    public void nextFrame() {
        long next = currentGeneration + 1L;
        if (next >= (1L << 47)) {
            // Extremely rare wrap (~4700 years at 60 FPS), reset safely
            for (int i = 0; i < CAPACITY; i++) {
                values.set(i, 0L);
            }
            next = 1L;
        }
        currentGeneration = next;
    }

    /**
     * Packs world tile coordinates (x, y, z) into a collision-free 64-bit key.
     * Supports x, y in [-2^25, 2^25-1] and z in [-64, 63].
     */
    public static long packCoord(int x, int y, int z) {
        long lx = ((long) x) & 0x3FFFFFFL;       // 26 bits
        long ly = ((long) y) & 0x3FFFFFFL;       // 26 bits
        long lz = ((long) (z + 64)) & 0xFFFL;    // 12 bits
        return (lx << 38) | (ly << 12) | lz;
    }

    private static int slotFor(long key) {
        long h = key ^ (key >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= (h >>> 33);
        return ((int) h) & MASK;
    }

    /**
     * Returns:
     *   1  if cached as BLOCKED
     *   0  if cached as CLEAR
     *  -1  if cache miss
     */
    public int lookup(long coordKey, int dirIndex) {
        int slot = slotFor(coordKey);
        long val = values.get(slot);
        long gen = currentGeneration;
        if ((val >>> 16) != gen) {
            misses.incrementAndGet();
            return -1;
        }
        if (keys.get(slot) != coordKey) {
            misses.incrementAndGet();
            return -1;
        }
        int validBit = 1 << (dirIndex + 8);
        if ((val & validBit) == 0L) {
            misses.incrementAndGet();
            return -1;
        }
        hits.incrementAndGet();
        return (val & (1L << dirIndex)) != 0L ? 1 : 0;
    }

    /**
     * Records a newly computed direction bit for {@code coordKey} in the current generation.
     * Thread-safe across concurrent worker threads.
     */
    public void store(long coordKey, int dirIndex, boolean blocked) {
        int slot = slotFor(coordKey);
        long gen = currentGeneration;
        long genPrefix = gen << 16;
        long validBit = 1L << (dirIndex + 8);
        long blockBit = blocked ? (1L << dirIndex) : 0L;

        for (int attempt = 0; attempt < 4; attempt++) {
            long oldVal = values.get(slot);
            long oldKey = keys.get(slot);
            if ((oldVal >>> 16) == gen && oldKey == coordKey) {
                // Merge new direction bit into existing entry for same square & frame
                long newVal = (oldVal | validBit) & ~(1L << dirIndex) | blockBit;
                if (values.compareAndSet(slot, oldVal, newVal)) {
                    return;
                }
            } else {
                // Replace stale generation or evicted slot cleanly:
                // Invalidate value first (set generation 0) so readers never observe mismatched key+value
                if (values.compareAndSet(slot, oldVal, 0L)) {
                    keys.set(slot, coordKey);
                    long freshVal = genPrefix | validBit | blockBit;
                    values.set(slot, freshVal);
                    return;
                }
            }
        }
    }

    public long getHits() { return hits.get(); }
    public long getMisses() { return misses.get(); }
    public long getMemoryBytes() { return (long) CAPACITY * 16L; }
    public void resetStats() { hits.set(0L); misses.set(0L); }
}
