package com.pz4cpu.cache;

import zombie.iso.LosUtil;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Frame-scoped, bounded, direct-mapped cache for {@code LosUtil.lineClear} queries.
 *
 * Eliminates redundant 3D Bresenham tile traversals when dozens/hundreds of zombies in a horde
 * perform identical line-of-sight queries within the same simulation frame (e.g., checking sight
 * to the same repeating sound, vehicle siren, or player tile).
 *
 * Automatically invalidated every frame (O(1) generation counter bump) AND whenever
 * {@code LosUtil.cachecleared} indicates world geometry/doors/windows changed.
 *
 * Memory footprint: 8,192 slots x 20 bytes = 160 KB fixed, zero heap allocation.
 * Called strictly on MainThread from {@code LosUtil.lineClear}.
 */
public final class LosQueryCache {

    private static final int CAPACITY = 1 << 13; // 8192 slots
    private static final int MASK = CAPACITY - 1;

    private static final LosUtil.TestResults[] RESULT_ENUM = LosUtil.TestResults.values();

    private final long[] keysA = new long[CAPACITY];
    private final long[] keysB = new long[CAPACITY];
    private final int[] genAndResult = new int[CAPACITY]; // [31..3 = generation] [2..0 = ordinal + 1]

    private int generation = 1;
    private final AtomicLong hits = new AtomicLong(0L);
    private final AtomicLong misses = new AtomicLong(0L);

    // Auto-adaptive bypass gate: if LOS rays rarely repeat (<15% hit rate over a 512-query probe),
    // skip hashing cleanly for 300 frames so unique-ray scenes pay ZERO cache-miss overhead.
    private static final int PROBE_WINDOW = 512;
    private static final int BYPASS_COOLDOWN_FRAMES = 300;
    private int probeHits = 0;
    private int probeMisses = 0;
    private int bypassFramesRemaining = 0;

    public void invalidateAll() {
        int next = generation + 1;
        if (next >= (1 << 27)) {
            java.util.Arrays.fill(genAndResult, 0);
            next = 1;
        }
        generation = next;
        if (bypassFramesRemaining > 0) {
            bypassFramesRemaining--;
            if (bypassFramesRemaining == 0) {
                probeHits = 0;
                probeMisses = 0;
            }
        }
    }

    public boolean isBypassed() {
        return bypassFramesRemaining > 0;
    }

    public static long packKeyA(int x0, int y0, int z0, int x1) {
        return (((long) (x0 & 0xFFFFF)) << 44)
             | (((long) (y0 & 0xFFFFF)) << 24)
             | (((long) ((z0 + 32) & 0xFF)) << 16)
             | ((long) (x1 & 0xFFFF));
    }

    public static long packKeyB(int x1, int y1, int z1, boolean ignoreDoors, int rangeTillWindows) {
        int clampedRange = Math.min(rangeTillWindows, 16383) & 0x3FFF;
        return (((long) ((x1 >>> 16) & 0xF)) << 60)
             | (((long) (y1 & 0xFFFFF)) << 40)
             | (((long) ((z1 + 32) & 0xFF)) << 32)
             | (ignoreDoors ? (1L << 31) : 0L)
             | ((long) clampedRange);
    }

    private static int slotFor(long a, long b) {
        long h = a ^ (b * 0x9E3779B97F4A7C15L);
        h ^= (h >>> 33);
        h *= 0xFF51AFD7ED558CCDL;
        h ^= (h >>> 33);
        h *= 0xC4CEB9FE1A85EC53L;
        h ^= (h >>> 33);
        return ((int) h) & MASK;
    }

    public LosUtil.TestResults get(int x0, int y0, int z0, int x1, int y1, int z1, boolean ignoreDoors, int rangeTillWindows) {
        if (bypassFramesRemaining > 0) {
            return null;
        }
        long ka = packKeyA(x0, y0, z0, x1);
        long kb = packKeyB(x1, y1, z1, ignoreDoors, rangeTillWindows);
        int slot = slotFor(ka, kb);
        int packed = genAndResult[slot];
        if ((packed >>> 3) == generation && keysA[slot] == ka && keysB[slot] == kb) {
            int ord = (packed & 7) - 1;
            if (ord >= 0 && ord < RESULT_ENUM.length) {
                hits.incrementAndGet();
                probeHits++;
                evaluateAdaptiveGate();
                return RESULT_ENUM[ord];
            }
        }
        misses.incrementAndGet();
        probeMisses++;
        evaluateAdaptiveGate();
        return null;
    }

    private void evaluateAdaptiveGate() {
        int total = probeHits + probeMisses;
        if (total >= PROBE_WINDOW) {
            if (probeHits * 100 < total * 15) {
                bypassFramesRemaining = BYPASS_COOLDOWN_FRAMES;
            }
            probeHits = 0;
            probeMisses = 0;
        }
    }

    public void put(int x0, int y0, int z0, int x1, int y1, int z1, boolean ignoreDoors, int rangeTillWindows, LosUtil.TestResults result) {
        if (result == null || bypassFramesRemaining > 0) return;
        long ka = packKeyA(x0, y0, z0, x1);
        long kb = packKeyB(x1, y1, z1, ignoreDoors, rangeTillWindows);
        int slot = slotFor(ka, kb);
        keysA[slot] = ka;
        keysB[slot] = kb;
        genAndResult[slot] = (generation << 3) | ((result.ordinal() + 1) & 7);
    }

    public long getHits() { return hits.get(); }
    public long getMisses() { return misses.get(); }
    public long getMemoryBytes() { return (long) CAPACITY * 20L; }
    public void resetStats() {
        hits.set(0L);
        misses.set(0L);
        probeHits = 0;
        probeMisses = 0;
        bypassFramesRemaining = 0;
    }
}
