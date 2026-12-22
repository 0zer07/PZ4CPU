package com.pz4cpu.core;

import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Dedicated low-latency multi-core worker pool tailored for real-time game frame barriers
 * plus priority-ordered asynchronous background tasks.
 *
 * Design highlights:
 * - Generation-based work-claiming parallel-for barrier: zero Future/Runnable allocation per chunk.
 * - Dynamic chunk claiming balances uneven per-entity workloads automatically.
 * - MainThread participates in chunk claiming so it never wastes cycles waiting at barriers.
 * - Brief spin-wait for back-to-back intra-frame barriers followed by LockSupport.park() when idle
 *   (zero polling CPU waste when the game is paused or menu-idle).
 * - Exposes actual JVM thread IDs for authentic ThreadMXBean per-worker CPU utilization telemetry.
 */
public final class WorkerPool {

    @FunctionalInterface
    public interface RangeConsumer {
        void accept(int workerIndex, int startInclusive, int endExclusive);
    }

    private static final class BatchState {
        volatile RangeConsumer consumer;
        volatile int count;
        volatile int chunkSize;
        volatile int activeWorkersAllowed;
        final AtomicInteger nextIndex = new AtomicInteger(0);
        final AtomicInteger workersRemaining = new AtomicInteger(0);
        volatile Throwable error;
        volatile long generation = 0L;
    }

    private final class Worker implements Runnable {
        final int workerIndex; // 1..N (0 is reserved for MainThread participation)
        volatile Thread thread;
        volatile long threadId = -1L;
        volatile boolean running = true;
        final AtomicLong tasksCompleted = new AtomicLong(0L);
        final AtomicLong execNanos = new AtomicLong(0L);
        final AtomicLong waitNanos = new AtomicLong(0L);
        private long lastSeenGeneration = 0L;

        Worker(int workerIndex) {
            this.workerIndex = workerIndex;
        }

        @Override
        public void run() {
            this.thread = Thread.currentThread();
            this.threadId = this.thread.threadId();
            int idleSpins = 0;

            while (running && !shutdown) {
                // 1. Check frame-critical parallel batch first
                long gen = batch.generation;
                if (gen != lastSeenGeneration) {
                    lastSeenGeneration = gen;
                    idleSpins = 0;
                    if (workerIndex <= batch.activeWorkersAllowed) {
                        executeBatchSlices(workerIndex);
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

                // 3. Short spin for back-to-back intra-frame barriers, then park cleanly
                if (idleSpins < SPIN_LIMIT) {
                    idleSpins++;
                    Thread.onSpinWait();
                } else {
                    LockSupport.park(this);
                    idleSpins = 0;
                }
            }
        }

        private void executeBatchSlices(int wIdx) {
            long startNs = System.nanoTime();
            int slices = 0;
            try {
                final RangeConsumer fn = batch.consumer;
                final int total = batch.count;
                final int step = batch.chunkSize;
                if (fn != null) {
                    while (true) {
                        int s = batch.nextIndex.getAndAdd(step);
                        if (s >= total) break;
                        int e = Math.min(total, s + step);
                        fn.accept(wIdx, s, e);
                        slices++;
                    }
                }
            } catch (Throwable t) {
                if (batch.error == null) {
                    batch.error = t;
                }
            } finally {
                long elapsed = System.nanoTime() - startNs;
                if (slices > 0) {
                    tasksCompleted.addAndGet(slices);
                    execNanos.addAndGet(elapsed);
                    totalTasksCompleted.addAndGet(slices);
                    totalWorkerExecNanos.addAndGet(elapsed);
                }
                if (batch.workersRemaining.decrementAndGet() == 0) {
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

    private final BatchState batch = new BatchState();
    private final PriorityBlockingQueue<ScheduledTask> asyncQueue = new PriorityBlockingQueue<>(128);
    private final AtomicLong asyncSeq = new AtomicLong(0L);
    private final AtomicInteger pendingAsyncTasks = new AtomicInteger(0);

    // Aggregate metrics
    private final AtomicLong totalTasksCompleted = new AtomicLong(0L);
    private final AtomicLong totalTasksSkipped = new AtomicLong(0L);
    private final AtomicLong totalWorkerExecNanos = new AtomicLong(0L);
    private final AtomicLong totalTaskWaitNanos = new AtomicLong(0L);

    private volatile Worker[] workers = new Worker[0];
    private volatile Thread barrierWaiter;
    private volatile boolean shutdown = false;

    public WorkerPool(int workerCount) {
        startWorkers(Math.max(1, workerCount));
    }

    private synchronized void startWorkers(int count) {
        Worker[] newWorkers = new Worker[count];
        for (int i = 0; i < count; i++) {
            Worker w = new Worker(i + 1);
            Thread t = new Thread(w, "PZ4CPU-Worker-" + (i + 1));
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY);
            w.thread = t;
            newWorkers[i] = w;
            t.start();
        }
        this.workers = newWorkers;
    }

    public synchronized void reconfigure(int newWorkerCount) {
        int clamped = Math.max(1, Math.min(32, newWorkerCount));
        if (clamped == workers.length && !shutdown) {
            return;
        }
        stopCurrentWorkers();
        shutdown = false;
        startWorkers(clamped);
    }

    private void stopCurrentWorkers() {
        Worker[] current = this.workers;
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
        Worker[] pool = this.workers;
        int workersToUse = Math.min(pool.length, Math.max(0, maxWorkers));

        // If only 1 chunk or 0 workers requested, run directly inline with zero barrier overhead
        int effChunk = Math.max(1, chunkSize);
        if (workersToUse == 0 || count <= effChunk || shutdown) {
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

        // Publish batch state cleanly before bumping volatile generation
        batch.consumer = consumer;
        batch.count = count;
        batch.chunkSize = effChunk;
        batch.activeWorkersAllowed = workersToUse;
        batch.error = null;
        batch.nextIndex.set(0);
        batch.workersRemaining.set(workersToUse);
        barrierWaiter = Thread.currentThread();

        // Release-publish batch to workers and wake them
        batch.generation = batch.generation + 1L;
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
            while (true) {
                int s = batch.nextIndex.getAndAdd(effChunk);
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

        // Wait for participating workers to complete their final slices
        int spins = 0;
        while (batch.workersRemaining.get() > 0) {
            if (spins < 800) {
                spins++;
                Thread.onSpinWait();
            } else {
                LockSupport.parkNanos(50_000L); // 50us safety park
            }
        }
        barrierWaiter = null;
        batch.consumer = null;

        Throwable err = mainError != null ? mainError : batch.error;
        if (err != null) {
            if (err instanceof RuntimeException re) throw re;
            throw new RuntimeException(err);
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
        for (Worker w : pool) {
            Thread t = w.thread;
            if (t != null) {
                LockSupport.unpark(t);
                break;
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
        asyncQueue.clear();
        pendingAsyncTasks.set(0);
        stopCurrentWorkers();
    }
}
