package com.pz4cpu.cache;

/**
 * Central Smart Cache Manager coordinating memory-bounded, frame-invalidated caches
 * with unified hit/miss telemetry and zero GC churn.
 */
public final class SmartCacheManager {

    private final BlockedAdjacencyCache adjacencyCache = new BlockedAdjacencyCache();
    private final LosQueryCache losCache = new LosQueryCache();
    private final FrameDistanceCache distanceCache = new FrameDistanceCache();
    private long frameTick = 0L;

    public void onNewFrame() {
        frameTick++;
        // Distance cache is frame-scoped (entities move every tick).
        distanceCache.nextFrame();
        // LOS cache is frame-scoped (with auto-adaptive miss bypass).
        losCache.invalidateAll();
        // BlockedAdjacency (walls/doors/windows) persists across frames until world geometry
        // invalidates (LosUtil.cachecleared or chunk load), with a 60-frame safety TTL.
        if ((frameTick % 60L) == 0L) {
            adjacencyCache.nextFrame();
        }
    }

    public void invalidateWorldGeometry() {
        adjacencyCache.nextFrame();
        losCache.invalidateAll();
    }

    public void invalidateLos() {
        losCache.invalidateAll();
        adjacencyCache.nextFrame();
    }

    public BlockedAdjacencyCache adjacency() { return adjacencyCache; }
    public LosQueryCache los() { return losCache; }
    public FrameDistanceCache distance() { return distanceCache; }

    public long getTotalHits() {
        return adjacencyCache.getHits() + losCache.getHits() + distanceCache.getHits();
    }

    public long getTotalMisses() {
        return adjacencyCache.getMisses() + losCache.getMisses() + distanceCache.getMisses();
    }

    public double getHitRatePercent() {
        long h = getTotalHits();
        long m = getTotalMisses();
        return (h + m) > 0 ? (h * 100.0) / (h + m) : 0.0;
    }

    public long getTotalMemoryBytes() {
        return adjacencyCache.getMemoryBytes() + losCache.getMemoryBytes() + distanceCache.getMemoryBytes();
    }

    public void resetStats() {
        adjacencyCache.resetStats();
        losCache.resetStats();
        distanceCache.resetStats();
    }
}
