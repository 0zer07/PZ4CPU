package com.pz4cpu.cache;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-frame, fixed-size, zero-allocation cache storing each moving object's squared distance
 * to the nearest local player. Eliminates repeated {@code DistTo(player)} sqrt calculations across
 * {@code MovingObjectUpdateScheduler.startFrame}, {@code IsoMovingObject.separate}, and rendering.
 *
 * Memory footprint: 8,192 slots x 12 bytes = 96 KB fixed.
 */
public final class FrameDistanceCache {

    private static final int CAPACITY = 1 << 13;
    private static final int MASK = CAPACITY - 1;

    private final int[] entityIds = new int[CAPACITY];
    private final int[] generations = new int[CAPACITY];
    private final float[] distSqValues = new float[CAPACITY];

    private int generation = 1;
    private final AtomicLong hits = new AtomicLong(0L);
    private final AtomicLong misses = new AtomicLong(0L);

    public void nextFrame() {
        int next = generation + 1;
        if (next <= 0) {
            java.util.Arrays.fill(generations, 0);
            next = 1;
        }
        generation = next;
    }

    private static int slotFor(int entityId) {
        int h = entityId * 0x9E3779B9;
        return (h ^ (h >>> 16)) & MASK;
    }

    /** Returns cached squared distance, or {@code -1.0f} on miss. */
    public float getDistSq(int entityId) {
        int slot = slotFor(entityId);
        if (generations[slot] == generation && entityIds[slot] == entityId) {
            hits.incrementAndGet();
            return distSqValues[slot];
        }
        misses.incrementAndGet();
        return -1.0F;
    }

    public void putDistSq(int entityId, float distSq) {
        int slot = slotFor(entityId);
        entityIds[slot] = entityId;
        distSqValues[slot] = distSq;
        generations[slot] = generation;
    }

    public long getHits() { return hits.get(); }
    public long getMisses() { return misses.get(); }
    public long getMemoryBytes() { return (long) CAPACITY * 12L; }
    public void resetStats() { hits.set(0L); misses.set(0L); }
}
