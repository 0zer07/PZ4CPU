package com.pz4cpu.core;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runtime thread-safety validation and per-feature circuit breaker.
 * If any individual optimization encounters unexpected exceptions (e.g., from an incompatible
 * game update or conflicting mod), ONLY that optimization is automatically disabled and falls
 * back cleanly to vanilla execution without crashing the game or corrupting saves.
 */
public final class ThreadSafetyGuard {

    public enum Feature {
        PARALLEL_ANIMATION("ParallelAnimation"),
        PARALLEL_SEPARATION("ParallelSeparation"),
        FAST_CONTACTS("FastContacts"),
        PARALLEL_MODEL_LIGHTS("ParallelModelLights"),
        PARALLEL_BUCKETS("ParallelBuckets"),
        CHUNK_PACER("ChunkStreamPacer"),
        ADJACENCY_CACHE("AdjacencyCache"),
        LOS_CACHE("LosCache"),
        DISTANCE_CACHE("DistanceCache");

        public final String label;
        Feature(String label) { this.label = label; }
    }

    private static final int TRIP_THRESHOLD = 3;

    private volatile Thread mainGameThread;
    private final ConcurrentHashMap<Feature, AtomicInteger> failureCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Feature, Boolean> tripped = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Feature, String> tripReasons = new ConcurrentHashMap<>();

    public ThreadSafetyGuard() {
        for (Feature f : Feature.values()) {
            failureCounts.put(f, new AtomicInteger(0));
            tripped.put(f, Boolean.FALSE);
        }
    }

    public void registerMainThread(Thread thread) {
        if (thread != null) {
            this.mainGameThread = thread;
        }
    }

    public Thread getMainGameThread() {
        return mainGameThread;
    }

    public boolean isMainThread() {
        Thread mt = mainGameThread;
        return mt == null || Thread.currentThread() == mt;
    }

    public boolean isWorkerThread() {
        return Thread.currentThread().getName().startsWith("PZ4CPU-Worker-");
    }

    public void assertMainThread(String operation) {
        if (isWorkerThread()) {
            throw new IllegalStateException("[PZ4CPU] ThreadSafetyViolation: " + operation
                + " called from worker thread " + Thread.currentThread().getName());
        }
    }

    public boolean isFeatureHealthy(Feature feature) {
        return !Boolean.TRUE.equals(tripped.get(feature));
    }

    public void tripFeature(Feature feature, String reason) {
        tripped.put(feature, Boolean.TRUE);
        tripReasons.put(feature, reason);
        System.err.println("[PZ4CPU] Circuit breaker TRIPPED for " + feature.label + ": " + reason
            + " (falling back to vanilla)");
    }

    public void recordFailure(Feature feature, Throwable t) {
        int count = failureCounts.get(feature).incrementAndGet();
        System.err.println("[PZ4CPU] Feature failure (" + count + "/" + TRIP_THRESHOLD + ") in "
            + feature.label + ": " + t);
        if (count == 1) {
            t.printStackTrace(System.err);
        }
        if (count >= TRIP_THRESHOLD) {
            tripFeature(feature, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    public void resetFeature(Feature feature) {
        failureCounts.get(feature).set(0);
        tripped.put(feature, Boolean.FALSE);
        tripReasons.remove(feature);
    }

    public String getTripReason(Feature feature) {
        return tripReasons.get(feature);
    }

    public int getFailureCount(Feature feature) {
        return failureCounts.get(feature).get();
    }
}
