package com.pz4cpu.core;

import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Dedicated low-latency multi-core worker pool tailored for real-time game frame barriers
 * plus priority-ordered asynchronous background tasks.
 *
 * Design highlights:
 * - Immutable per-batch snapshot publication: prevents generation/activeWorkersAllowed race
 *   conditions and double-decrement barrier corruption.
 * - Dekker-style parked flag + bounded safety park: prevents lost wakeups between poll() and park().
 * - Dynamic chunk claiming balances uneven per-entity workloads automatically.
 * - MainThread participates in chunk claiming so it never wastes cycles waiting at barriers.
 * - Lifecycle lock coordinates parallelFor(), reconfigure(), and shutdown() safely.
 * - Barrier safety timeout + periodic re-unpark prevents permanent MainThread freezes.
 * - Exposes actual JVM thread IDs for authentic ThreadMXBean per-worker CPU utilization telemetry.
 */
public final class WorkerPool {

    @FunctionalInterface
    public interface RangeConsumer {
        void accept(int workerIndex, int startInclusive, int endExclusive);
    }

    /**
     * Immutable per-dispatch batch descriptor. Workers read a single volatile reference
     * to this object so fields from different generations can never be mixed.
     */
    private static final class Batch {
        final long generation;
        final RangeConsumer consumer;
        final int count;
        final int chunkSize;
        final int activeWorkersAllowed;
        final AtomicInteger nextIndex = new AtomicInteger(0);
        final AtomicInteger workersRemaining;
        final AtomicReference<Throwable> error = new AtomicReference<>();
        volatile boolean cancelled = false;

        Batch(long generation, RangeConsumer consumer, int count, int chunkSize, int activeWorkersAllowed) {
            this.generation = generation;
            this.consumer = consumer;
            this.count = count;
            this.chunkSize = chunkSize;
            this.activeWorkersAllowed = activeWorkersAllowed;
            this.workersRemaining = new AtomicInteger(activeWorkersAllowed);
        }
    }

    private final class Worker implements Runnable {
        final int workerIndex; // 1..N (0 is reserved for MainThread participation)
        volatile Thread thread;
        volatile long threadId = -1L;
        volatile boolean running = true;
        volatile boolean parked = false;
        final AtomicLong tasksCompleted = new AtomicLong(0L);
        final AtomicLong execNanos = new AtomicLong(0L);
        final AtomicLong waitNanos = new AtomicLong(0L);
        private long lastSeenGeneration;

        Worker(int workerIndex, long initialGeneration) {
            this.workerIndex = workerIndex;
            this.lastSeenGeneration = initialGeneration;
        }

        @Override
        public void run() {
            this.thread = Thread.currentThread();
            this.threadId = this.thread.threadId();
            int idleSpins = 0;

            while (running && !shutdown) {
                // 1. Check frame-critical parallel batch first via single immutable snapshot
                Batch b = currentBatch;
                if (b != null && b.generation != lastSeenGeneration) {
                    lastSeenGeneration = b.generation;
                    idleSpins = 0;
                    if (workerIndex <= b.activeWorkersAllowed) {
                        executeBatchSlices(workerIndex, b);
                    }
                    continue;
                }

                // 2. Check priority async queue when no frame barrier is pending
                ScheduledTask task = asyncQueue.poll();
                if (task != null) {
                    idleSpins = 0;
                    pendingAsyncTasks.decrementAndGet();
                    executeAsyncTask(task);
                    continue;
                }

                // 3. Short spin for back-to-back intra-frame barriers, then Dekker-safe park
                if (idleSpins < SPIN_LIMIT) {
                    idleSpins++;
                    Thread.onSpinWait();
                } else {
                    parked = true;
                    // Re-check all wake conditions AFTER publishing parked=true to prevent lost wakeups
                    Batch recheck = currentBatch;
                    if (!running || shutdown
                            || (recheck != null && recheck.generation != lastSeenGeneration)
                            || !asyncQueue.isEmpty()) {
                        parked = false;
                        idleSpins = 0;
                        continue;
                    }
                    LockSupport.parkNanos(this, WORKER_PARK_SAFETY_NANOS);
                    parked = false;
                    idleSpins = 0;
                }
            }
        }

        private void executeBatchSlices(int wIdx, Batch b) {
            long startNs = System.nanoTime();
            int slices = 0;
            try {
                final RangeConsumer fn = b.consumer;
                final int total = b.count;
                final int step = b.chunkSize;
                if (fn != null) {
                    while (!b.cancelled) {
                        int s = b.nextIndex.getAndAdd(step);
                        if (s >= total) break;
                        int e = Math.min(total, s + step);
                        fn.accept(wIdx, s, e);
                        slices++;
                    }
                }
            } catch (Throwable t) {
                b.error.compareAndSet(null, t);
            } finally {
                long elapsed = System.nanoTime() - startNs;
                if (slices > 0) {
                    tasksCompleted.addAndGet(slices);
                    execNanos.addAndGet(elapsed);
                    totalTasksCompleted.addAndGet(slices);
                    totalWorkerExecNanos.addAndGet(elapsed);
                }
                if (b.workersRemaining.decrementAndGet() == 0) {
                    Thread mt = barrierWaiter;
                    if (mt != null) {
                        LockSupport.unpark(mt);
                    }
                }
            }
        }

        private void executeAsyncTask(ScheduledTask task) {
            long now = System.nanoTime();
            if (task.isCancelled() || task.isExpired(now)) {
                totalTasksSkipped.incrementAndGet();
                return;
            }
            long waited = Math.max(0L, now - task.enqueueNanos);
            waitNanos.addAndGet(waited);
            totalTaskWaitNanos.addAndGet(waited);
            long t0 = System.nanoTime();
            try {
                task.work.run();
            } catch (Throwable t) {
                System.err.println("[PZ4CPU] Async task failed (" + task.name + "): " + t);
            } finally {
                long dt = System.nanoTime() - t0;
                execNanos.addAndGet(dt);
                tasksCompleted.incrementAndGet();
                totalTasksCompleted.incrementAndGet();
                totalWorkerExecNanos.addAndGet(dt);
            }
        }
    }

    private static final int SPIN_LIMIT = 400; // ~20-40us spin window before OS park
    private static final long WORKER_PARK_SAFETY_NANOS = 5_000_000L; // 5ms bounded safety park
    private static final long BARRIER_REUNPARK_INTERVAL_NANOS = 2_000_000L; // 2ms defense-in-depth re-unpark
    private static final long BARRIER_TIMEOUT_NANOS = 2_000_000_000L; // 2s watchdog prevents permanent MainThread freeze

    private final ReentrantLock poolLock = new ReentrantLock();
    private final PriorityBlockingQueue<ScheduledTask> asyncQueue = new PriorityBlockingQueue<>(128);
    private final AtomicLong asyncSeq = new AtomicLong(0L);
    private final AtomicInteger pendingAsyncTasks = new AtomicInteger(0);
    private final AtomicInteger asyncWakeCursor = new AtomicInteger(0);

    // Aggregate metrics
    private final AtomicLong totalTasksCompleted = new AtomicLong(0L);
    private final AtomicLong totalTasksSkipped = new AtomicLong(0L);
    private final AtomicLong totalWorkerExecNanos = new AtomicLong(0L);
    private final AtomicLong totalTaskWaitNanos = new AtomicLong(0L);

    private volatile Batch currentBatch = null;
    private long nextGeneration = 0L;

    private volatile Worker[] workers = new Worker[0];
    private volatile Thread barrierWaiter;
    private volatile boolean shutdown = false;

    public WorkerPool(int workerCount) {
        poolLock.lock();
        try {
            startWorkersLocked(Math.max(1, workerCount));
        } finally {
            poolLock.unlock();
        }
    }

    private void startWorkersLocked(int count) {
        long initGen = this.nextGeneration;
        Worker[] newWorkers = new Worker[count];
        for (int i = 0; i < count; i++) {
            Worker w = new Worker(i + 1, initGen);
            Thread t = new Thread(w, "PZ4CPU-Worker-" + (i + 1));
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY);
            w.thread = t;
            newWorkers[i] = w;
            t.start();
        }
        this.workers = newWorkers;
    }

    public void reconfigure(int newWorkerCount) {
        poolLock.lock();
        try {
            int clamped = Math.max(1, Math.min(32, newWorkerCount));
            if (clamped == workers.length && !shutdown) {
                return;
            }
            stopCurrentWorkersLocked();
            shutdown = false;
            startWorkersLocked(clamped);
        } finally {
            poolLock.unlock();
        }
    }

    private void stopCurrentWorkersLocked() {
        Worker[] current = this.workers;
        this.workers = new Worker[0];
        for (Worker w : current) {
            w.running = false;
            Thread t = w.thread;
            if (t != null) {
                LockSupport.unpark(t);
            }
        }
        for (Worker w : current) {
            Thread t = w.thread;
            if (t != null && t != Thread.currentThread()) {
                try {
                    t.join(500L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * Executes {@code consumer} over {@code [0, count)} in parallel across up to {@code maxWorkers}
     * dedicated worker threads PLUS the calling MainThread, returning only after all ranges finish.
     *
     * Must only be called from the Main Game Thread (non-reentrant).
     */
    public void parallelFor(int count, int chunkSize, int maxWorkers, RangeConsumer consumer) {
        if (count <= 0) return;

        int effChunk = Math.max(1, chunkSize);
        if (maxWorkers <= 0 || count <= effChunk || shutdown) {
            consumer.accept(0, 0, count);
            totalTasksCompleted.incrementAndGet();
            return;
        }

        poolLock.lock();
        try {
            Worker[] pool = this.workers;
            int workersToUse = Math.min(pool.length, maxWorkers);
            if (workersToUse == 0 || shutdown) {
                consumer.accept(0, 0, count);
                totalTasksCompleted.incrementAndGet();
                return;
            }

            // Cap participating workers to number of extra chunks beyond MainThread's first chunk
            int numChunks = (count + effChunk - 1) / effChunk;
            workersToUse = Math.min(workersToUse, numChunks - 1);
            if (workersToUse <= 0) {
                consumer.accept(0, 0, count);
                totalTasksCompleted.incrementAndGet();
                return;
            }

            // Publish immutable batch snapshot atomically before waking workers
            long gen = ++this.nextGeneration;
            Batch b = new Batch(gen, consumer, count, effChunk, workersToUse);
            this.barrierWaiter = Thread.currentThread();
            this.currentBatch = b;

            for (int i = 0; i < workersToUse; i++) {
                Thread t = pool[i].thread;
                if (t != null) {
                    LockSupport.unpark(t);
                }
            }

            // MainThread participates as workerIndex 0
            int mainSlices = 0;
            Throwable mainError = null;
            try {
                while (!b.cancelled) {
                    int s = b.nextIndex.getAndAdd(effChunk);
                    if (s >= count) break;
                    int e = Math.min(count, s + effChunk);
                    consumer.accept(0, s, e);
                    mainSlices++;
                }
            } catch (Throwable t) {
                mainError = t;
            }
            if (mainSlices > 0) {
                totalTasksCompleted.addAndGet(mainSlices);
            }

            // Wait for participating workers to complete their final slices (with safety watchdog)
            int spins = 0;
            long waitStartNs = 0L;
            long lastReunparkNs = 0L;
            boolean timedOut = false;

            while (b.workersRemaining.get() > 0 && !shutdown) {
                if (spins < 800) {
                    spins++;
                    Thread.onSpinWait();
                } else {
                    long now = System.nanoTime();
                    if (waitStartNs == 0L) {
                        waitStartNs = now;
                        lastReunparkNs = now;
                    } else if (now - waitStartNs >= BARRIER_TIMEOUT_NANOS) {
                        b.cancelled = true;
                        timedOut = true;
                        break;
                    } else if (now - lastReunparkNs >= BARRIER_REUNPARK_INTERVAL_NANOS) {
                        lastReunparkNs = now;
                        for (int i = 0; i < workersToUse; i++) {
                            Thread t = pool[i].thread;
                            if (t != null) {
                                LockSupport.unpark(t);
                            }
                        }
                    }
                    LockSupport.parkNanos(50_000L); // 50us safety park
                }
            }
            this.barrierWaiter = null;

            if (timedOut) {
                int remaining = b.workersRemaining.get();
                System.err.println("[PZ4CPU] WorkerPool barrier timeout after "
                    + (BARRIER_TIMEOUT_NANOS / 1_000_000L) + " ms (remaining=" + remaining
                    + ", gen=" + gen + "). Triggering safe vanilla fallback.");
                throw new RuntimeException("PZ4CPU WorkerPool barrier timeout (remaining=" + remaining + ")");
            }

            Throwable err = mainError != null ? mainError : b.error.get();
            if (err != null) {
                if (err instanceof RuntimeException re) throw re;
                throw new RuntimeException(err);
            }
        } finally {
            poolLock.unlock();
        }
    }

    /**
     * Submits a non-blocking priority task for asynchronous execution between or during frames.
     */
    public ScheduledTask submitAsync(String name, TaskPriority priority, long deadlineNanos, Runnable work) {
        if (shutdown || work == null) return null;
        ScheduledTask task = new ScheduledTask(asyncSeq.incrementAndGet(), name, priority, deadlineNanos, work);
        pendingAsyncTasks.incrementAndGet();
        asyncQueue.offer(task);
        Worker[] pool = this.workers;
        int len = pool.length;
        if (len > 0) {
            // Prefer waking a parked worker first so idle threads pick up async work immediately
            int start = Math.floorMod(asyncWakeCursor.getAndIncrement(), len);
            Thread fallback = null;
            for (int i = 0; i < len; i++) {
                Worker w = pool[(start + i) % len];
                Thread t = w.thread;
                if (t == null) continue;
                if (w.parked) {
                    LockSupport.unpark(t);
                    return task;
                }
                if (fallback == null) {
                    fallback = t;
                }
            }
            if (fallback != null) {
                LockSupport.unpark(fallback);
            }
        }
        return task;
    }

    public int getWorkerCount() {
        return workers.length;
    }

    public long[] getWorkerThreadIds() {
        Worker[] pool = this.workers;
        long[] ids = new long[pool.length];
        for (int i = 0; i < pool.length; i++) {
            ids[i] = pool[i].threadId;
        }
        return ids;
    }

    public long[] getWorkerExecNanosSnapshot() {
        Worker[] pool = this.workers;
        long[] execs = new long[pool.length];
        for (int i = 0; i < pool.length; i++) {
            execs[i] = pool[i].execNanos.get();
        }
        return execs;
    }

    public int getPendingAsyncTaskCount() {
        return Math.max(0, pendingAsyncTasks.get());
    }

    public long getTotalTasksCompleted() {
        return totalTasksCompleted.get();
    }

    public long getTotalTasksSkipped() {
        return totalTasksSkipped.get();
    }

    public long getTotalWorkerExecNanos() {
        return totalWorkerExecNanos.get();
    }

    public long getTotalTaskWaitNanos() {
        return totalTaskWaitNanos.get();
    }

    public void shutdown() {
        shutdown = true;
        Batch b = currentBatch;
        if (b != null) {
            b.cancelled = true;
        }
        Thread mt = barrierWaiter;
        if (mt != null) {
            LockSupport.unpark(mt);
        }
        asyncQueue.clear();
        pendingAsyncTasks.set(0);
        poolLock.lock();
        try {
            stopCurrentWorkersLocked();
        } finally {
            poolLock.unlock();
        }
    }
}
