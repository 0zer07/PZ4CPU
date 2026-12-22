package com.pz4cpu.core;

import com.pz4cpu.config.EngineConfig;

/**
 * Adaptive Dynamic Task Scheduler.
 * Decides per workload whether a batch should run:
 * - INLINE on MainThread (when estimated cost < dispatch overhead, avoiding barrier latency)
 * - PARALLEL across N workers + MainThread (with dynamically tuned chunk granularity)
 * - ASYNC on worker queue (for non-frame-blocking background jobs)
 * - SKIPPED (when stale or expired)
 *
 * Uses an exponential moving average (EMA) of measured per-item execution time so thresholds
 * automatically adapt to the user's exact CPU speed (e.g. Ryzen 5 5500 vs slower/faster CPUs).
 */
public final class DynamicTaskScheduler {

    public enum WorkloadType {
        ANIMATION("Animation", 18_000L),          // ~18us/zombie measured initial estimate
        SEPARATION("Separation", 1_500L),         // ~1.5us/zombie measured initial estimate
        MODEL_LIGHTS("ModelLights", 1_500L),      // ~1.5us/character measured initial estimate
        BUCKET_CLASSIFY("BucketClassify", 200L),  // ~0.2us/object measured initial estimate
        CONTACTS("Contacts", 50L);                // ~50ns/contact (swept-AABB runs inline below ~1500 pairs)

        public final String label;
        public final long defaultNanosPerItem;

        WorkloadType(String label, long defaultNanosPerItem) {
            this.label = label;
            this.defaultNanosPerItem = defaultNanosPerItem;
        }
    }

    public enum ExecutionDecision {
        INLINE,
        PARALLEL
    }

    public static final class DispatchPlan {
        public final ExecutionDecision decision;
        public final int workersToUse;
        public final int chunkSize;

        public DispatchPlan(ExecutionDecision decision, int workersToUse, int chunkSize) {
            this.decision = decision;
            this.workersToUse = workersToUse;
            this.chunkSize = chunkSize;
        }
    }

    // Mode-adaptive barrier threshold: engage workers whenever work clearly exceeds LockSupport wakeup cost
    private long minParallelWorkNanos() {
        return switch (config.getPerformanceMode()) {
            case CONSERVATIVE -> 45_000L;
            case BALANCED -> 22_000L;
            case AGGRESSIVE -> 12_000L;
        };
    }

    private static int minChunkFor(WorkloadType type) {
        return switch (type) {
            case ANIMATION -> 2;
            case SEPARATION, MODEL_LIGHTS -> 6;
            case BUCKET_CLASSIFY -> 16;
            case CONTACTS -> 32;
        };
    }

    private final EngineConfig config;
    private final WorkerPool pool;
    private final double[] emaNanosPerItem;

    public DynamicTaskScheduler(EngineConfig config, WorkerPool pool) {
        this.config = config;
        this.pool = pool;
        WorkloadType[] types = WorkloadType.values();
        this.emaNanosPerItem = new double[types.length];
        for (int i = 0; i < types.length; i++) {
            this.emaNanosPerItem[i] = types[i].defaultNanosPerItem;
        }
    }

    /**
     * Computes whether to execute inline or in parallel, how many workers to engage,
     * and the optimal chunk size for load balancing without excessive atomic contention.
     */
    public DispatchPlan planBatch(WorkloadType type, int itemCount) {
        if (!config.isEnabled() || itemCount <= 1 || pool.getWorkerCount() <= 0) {
            return new DispatchPlan(ExecutionDecision.INLINE, 0, Math.max(1, itemCount));
        }

        int minItems = minBatchFor(type);
        if (itemCount < minItems) {
            return new DispatchPlan(ExecutionDecision.INLINE, 0, itemCount);
        }

        double estTotalNanos = itemCount * emaNanosPerItem[type.ordinal()];
        long minWorkNs = minParallelWorkNanos();
        if (estTotalNanos < minWorkNs) {
            return new DispatchPlan(ExecutionDecision.INLINE, 0, itemCount);
        }

        int availableWorkers = pool.getWorkerCount();
        // Scale active workers smoothly with batch cost (avoid waking 8 threads for tiny work,
        // while readily engaging 3-5 cores on moderate zombie/model batches)
        double stepNs = Math.max(12_000.0, minWorkNs * 0.85);
        int idealTotalThreads = (int) Math.min(availableWorkers + 1L, Math.max(2L, (long) Math.ceil(estTotalNanos / stepNs)));
        int workersToUse = Math.max(1, Math.min(availableWorkers, idealTotalThreads - 1));

        // Aim for ~2-3 dynamic chunks per participating thread for automatic load-balancing
        int targetChunks = Math.max((workersToUse + 1) * 2, 4);
        int minChunk = minChunkFor(type);
        int chunkSize = Math.max(minChunk, Math.min(64, (itemCount + targetChunks - 1) / targetChunks));
        return new DispatchPlan(ExecutionDecision.PARALLEL, workersToUse, chunkSize);
    }

    public void executeBatch(WorkloadType type, int itemCount, WorkerPool.RangeConsumer consumer) {
        if (itemCount <= 0) return;
        DispatchPlan plan = planBatch(type, itemCount);
        long t0 = System.nanoTime();
        if (plan.decision == ExecutionDecision.INLINE) {
            consumer.accept(0, 0, itemCount);
        } else {
            pool.parallelFor(itemCount, plan.chunkSize, plan.workersToUse, consumer);
        }
        long elapsed = System.nanoTime() - t0;
        // Estimate single-thread equivalent CPU work accurately across all participating threads,
        // with a conservative floor so an unusually empty batch never permanently starves workers.
        int threadsUsed = plan.decision == ExecutionDecision.INLINE ? 1 : (plan.workersToUse + 1);
        double effectiveScale = threadsUsed == 1 ? 1.0 : (1.0 + 0.65 * (threadsUsed - 1));
        double perItem = (elapsed * effectiveScale) / Math.max(1, itemCount);
        double floor = type.defaultNanosPerItem * 0.30;
        double clamped = Math.max(floor, Math.min(perItem, 250_000.0));
        int idx = type.ordinal();
        emaNanosPerItem[idx] = emaNanosPerItem[idx] * 0.90 + clamped * 0.10;
    }

    public ScheduledTask scheduleAsync(String name, TaskPriority priority, long maxLatencyMs, Runnable work) {
        long deadline = maxLatencyMs > 0L ? System.nanoTime() + maxLatencyMs * 1_000_000L : 0L;
        return pool.submitAsync(name, priority, deadline, work);
    }

    private int minBatchFor(WorkloadType type) {
        return switch (type) {
            case ANIMATION -> config.getMinAnimationBatchSize();
            case SEPARATION -> config.getMinSeparationBatchSize();
            case MODEL_LIGHTS -> config.getMinModelLightBatchSize();
            case BUCKET_CLASSIFY -> config.getMinBucketBatchSize();
            case CONTACTS -> 32;
        };
    }

    public double getEstimatedNanosPerItem(WorkloadType type) {
        return emaNanosPerItem[type.ordinal()];
    }
}
