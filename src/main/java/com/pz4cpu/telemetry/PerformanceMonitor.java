package com.pz4cpu.telemetry;

import com.pz4cpu.cache.SmartCacheManager;
import com.pz4cpu.core.WorkerPool;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Authentic JVM performance monitor, MainThread phase breakdown, and zero-overhead spike profiler.
 *
 * Uses {@link ThreadMXBean#getThreadCpuTime(long)} to compute real per-thread CPU utilization
 * for the Main Game Thread and each PZ4CPU worker thread. Separates STW GC pause time from
 * concurrent collector cycles (e.g., Shenandoah Cycles), breaks down MainThread frame time into
 * ChunkLoad / CellWorld / RenderSubmit / Other, and captures the exact top game/mod method ONLY
 * when a single frame stalls beyond 25 ms.
 */
public final class PerformanceMonitor {

    public static final class Snapshot {
        public final double fps;
        public final double avgFrameMs;
        public final double p99FrameMs;     // 1% low frame time (ms)
        public final double onePercentLowFps;
        public final double maxFrameMs;
        public final int spikeCount;        // frames > 25ms in sample window
        public final double mainThreadMs;
        public final double workerCpuMsPerFrame;
        public final double mainThreadCpuPct;
        public final double[] workerCpuPct;
        public final double tasksPerSecond;
        public final int pendingTasks;
        public final double avgTaskExecUs;
        public final double avgTaskWaitUs;
        public final double cacheHitRatePct;
        public final long cacheHits;
        public final long cacheMisses;
        public final long usedRamMb;
        public final long maxRamMb;
        public final long gcCountDelta;
        public final long gcTimeMsDelta;       // STW pause ms (e.g. Shenandoah Pauses)
        public final long gcConcurrentMsDelta; // Background concurrent GC cycle ms
        public final double animMs;
        public final double sepMs;
        public final double contactMs;
        public final double lightMs;
        public final double bucketMs;
        public final double chunkMs;
        public final double cellMs;
        public final double renderMs;
        public final double otherMs;
        public final int chunksWaiting;
        public final int lastAnimBatch;
        public final int lastSepBatch;
        public final boolean animYieldedToViewpoint;
        public final String topSpikeHotspot;
        public final boolean threadCpuTimeSupported;

        Snapshot(
            double fps, double avgFrameMs, double p99FrameMs, double maxFrameMs, int spikeCount,
            double mainThreadMs, double workerCpuMsPerFrame,
            double mainThreadCpuPct, double[] workerCpuPct,
            double tasksPerSecond, int pendingTasks, double avgTaskExecUs, double avgTaskWaitUs,
            double cacheHitRatePct, long cacheHits, long cacheMisses,
            long usedRamMb, long maxRamMb, long gcCountDelta, long gcTimeMsDelta, long gcConcurrentMsDelta,
            double animMs, double sepMs, double contactMs, double lightMs, double bucketMs,
            double chunkMs, double cellMs, double renderMs, double otherMs, int chunksWaiting,
            int lastAnimBatch, int lastSepBatch, boolean animYieldedToViewpoint, String topSpikeHotspot,
            boolean threadCpuTimeSupported
        ) {
            this.fps = fps;
            this.avgFrameMs = avgFrameMs;
            this.p99FrameMs = p99FrameMs;
            this.onePercentLowFps = p99FrameMs > 0.001 ? (1000.0 / p99FrameMs) : 0.0;
            this.maxFrameMs = maxFrameMs;
            this.spikeCount = spikeCount;
            this.mainThreadMs = mainThreadMs;
            this.workerCpuMsPerFrame = workerCpuMsPerFrame;
            this.mainThreadCpuPct = mainThreadCpuPct;
            this.workerCpuPct = workerCpuPct;
            this.tasksPerSecond = tasksPerSecond;
            this.pendingTasks = pendingTasks;
            this.avgTaskExecUs = avgTaskExecUs;
            this.avgTaskWaitUs = avgTaskWaitUs;
            this.cacheHitRatePct = cacheHitRatePct;
            this.cacheHits = cacheHits;
            this.cacheMisses = cacheMisses;
            this.usedRamMb = usedRamMb;
            this.maxRamMb = maxRamMb;
            this.gcCountDelta = gcCountDelta;
            this.gcTimeMsDelta = gcTimeMsDelta;
            this.gcConcurrentMsDelta = gcConcurrentMsDelta;
            this.animMs = animMs;
            this.sepMs = sepMs;
            this.contactMs = contactMs;
            this.lightMs = lightMs;
            this.bucketMs = bucketMs;
            this.chunkMs = chunkMs;
            this.cellMs = cellMs;
            this.renderMs = renderMs;
            this.otherMs = otherMs;
            this.chunksWaiting = chunksWaiting;
            this.lastAnimBatch = lastAnimBatch;
            this.lastSepBatch = lastSepBatch;
            this.animYieldedToViewpoint = animYieldedToViewpoint;
            this.topSpikeHotspot = topSpikeHotspot;
            this.threadCpuTimeSupported = threadCpuTimeSupported;
        }
    }

    private static final int FRAME_RING_SIZE = 240;
    private static final long SPIKE_WATCHDOG_THRESHOLD_NS = 25_000_000L; // 25 ms
    private static final long SPIKE_HOTSPOT_TTL_NS = 10_000_000_000L;    // expire hotspot label after 10s smooth

    private final ThreadMXBean threadBean;
    private final boolean cpuTimeSupported;
    private final MemoryMXBean memoryBean;
    private final List<GarbageCollectorMXBean> gcBeans;

    private final double[] frameTimesMs = new double[FRAME_RING_SIZE];
    private final double[] mainTimesMs = new double[FRAME_RING_SIZE];
    private final double[] sortedBuf = new double[FRAME_RING_SIZE];
    private int frameRingIdx = 0;
    private int frameRingCount = 0;

    private long lastFrameStartNs = 0L;
    private volatile long currentFrameWorkStartNs = 0L;
    private volatile boolean inFrame = false;
    private volatile long frameSeq = 0L;
    private volatile Thread mainThreadRef = null;
    private long mainThreadId = -1L;

    // Passive spike watchdog (ZERO overhead when frames < 25ms)
    private volatile boolean watchdogRunning = false;
    private Thread watchdogThread;
    private volatile String lastSpikeHotspot = "none";
    private volatile long lastSpikeWallNs = 0L;

    // Rolling subsystem & phase EMAs (ms)
    private double emaAnimMs;
    private double emaSepMs;
    private double emaContactMs;
    private double emaLightMs;
    private double emaBucketMs;
    private double emaChunkMs;
    private double emaCellTotalMs;
    private double emaRenderMs;
    private int lastAnimBatch;
    private int lastSepBatch;
    private int lastChunksWaiting;
    private volatile boolean animYieldedToViewpoint = false;

    // Per-frame accumulators (handles multi-player chunkMap loops cleanly)
    private long frameChunkNanos = 0L;
    private long frameCellNanos = 0L;
    private long frameRenderNanos = 0L;

    // Interval baselines for authentic ThreadMXBean CPU%, per-worker execNanos, & rate sampling
    private long lastSampleWallNs = System.nanoTime();
    private long lastMainCpuNs = 0L;
    private long[] lastWorkerCpuNs = new long[0];
    private long[] lastWorkerExecNsByWorker = new long[0];
    private long lastTasksCompleted = 0L;
    private long lastWorkerExecNs = 0L;
    private long lastTaskWaitNs = 0L;
    private long lastCacheHits = 0L;
    private long lastCacheMisses = 0L;
    private double lastIntervalCacheHitRatePct = 0.0;
    private long lastGcPauseCount = 0L;
    private long lastGcPauseTimeMs = 0L;
    private long lastGcCycleTimeMs = 0L;
    private long framesInWindow = 0L;

    private volatile Snapshot latestSnapshot;

    public PerformanceMonitor() {
        this.threadBean = ManagementFactory.getThreadMXBean();
        boolean supported = false;
        try {
            supported = threadBean.isThreadCpuTimeSupported();
            if (supported && !threadBean.isThreadCpuTimeEnabled()) {
                threadBean.setThreadCpuTimeEnabled(true);
            }
        } catch (Throwable ignored) {
            supported = false;
        }
        this.cpuTimeSupported = supported;
        this.memoryBean = ManagementFactory.getMemoryMXBean();
        this.gcBeans = ManagementFactory.getGarbageCollectorMXBeans();
        this.latestSnapshot = new Snapshot(
            0, 0, 0, 0, 0, 0, 0, 0, new double[0], 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, false, "none", supported
        );
    }

    public void onFrameBegin() {
        long now = System.nanoTime();
        if (mainThreadId == -1L) {
            Thread mt = Thread.currentThread();
            mainThreadRef = mt;
            mainThreadId = mt.threadId();
            ensureSpikeWatchdogStarted();
        }
        if (lastFrameStartNs != 0L) {
            double dtMs = (now - lastFrameStartNs) / 1_000_000.0;
            if (dtMs > 0.0 && dtMs < 5000.0) {
                frameTimesMs[frameRingIdx] = dtMs;
            }
        }
        frameChunkNanos = 0L;
        frameCellNanos = 0L;
        frameRenderNanos = 0L;
        lastFrameStartNs = now;
        currentFrameWorkStartNs = now;
        frameSeq++;
        inFrame = true;
    }

    public void onFrameEnd(WorkerPool pool, SmartCacheManager caches, boolean animYielded) {
        inFrame = false;
        this.animYieldedToViewpoint = animYielded;
        long now = System.nanoTime();
        if (currentFrameWorkStartNs != 0L) {
            double workMs = (now - currentFrameWorkStartNs) / 1_000_000.0;
            mainTimesMs[frameRingIdx] = workMs;
            frameRingIdx = (frameRingIdx + 1) % FRAME_RING_SIZE;
            if (frameRingCount < FRAME_RING_SIZE) {
                frameRingCount++;
            }
            framesInWindow++;

            emaChunkMs = ema(emaChunkMs, frameChunkNanos / 1_000_000.0);
            emaCellTotalMs = ema(emaCellTotalMs, frameCellNanos / 1_000_000.0);
            emaRenderMs = ema(emaRenderMs, frameRenderNanos / 1_000_000.0);
        }

        // Refresh sampled ThreadMXBean / GC / Memory metrics ~2x per second (low overhead!)
        if (now - lastSampleWallNs >= 500_000_000L) {
            refreshSnapshot(now, pool, caches);
        }
    }

    public void onFrameEnd(WorkerPool pool, SmartCacheManager caches) {
        onFrameEnd(pool, caches, animYieldedToViewpoint);
    }

    private synchronized void ensureSpikeWatchdogStarted() {
        if (watchdogRunning) return;
        watchdogRunning = true;
        watchdogThread = new Thread(() -> {
            long lastSampledSeq = -1L;
            while (watchdogRunning) {
                try {
                    Thread.sleep(12L);
                    if (!inFrame) continue;
                    long seq = frameSeq;
                    if (seq == lastSampledSeq) continue;
                    long elapsed = System.nanoTime() - currentFrameWorkStartNs;
                    if (elapsed < SPIKE_WATCHDOG_THRESHOLD_NS) continue;
                    Thread mt = mainThreadRef;
                    if (mt == null) continue;
                    lastSampledSeq = seq;
                    StackTraceElement[] stack = mt.getStackTrace();
                    String hotspot = extractTopHotspot(stack);
                    if (hotspot != null) {
                        lastSpikeHotspot = hotspot;
                        lastSpikeWallNs = System.nanoTime();
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable ignored) {
                }
            }
        }, "PZ4CPU-SpikeWatchdog");
        watchdogThread.setDaemon(true);
        watchdogThread.setPriority(Thread.MIN_PRIORITY);
        watchdogThread.start();
    }

    private static String extractTopHotspot(StackTraceElement[] stack) {
        if (stack == null || stack.length == 0) return null;
        for (StackTraceElement el : stack) {
            String cn = el.getClassName();
            if (cn.startsWith("java.") || cn.startsWith("jdk.") || cn.startsWith("sun.")
                || cn.startsWith("com.pz4cpu.")) {
                continue;
            }
            int dot = cn.lastIndexOf('.');
            String simple = dot >= 0 ? cn.substring(dot + 1) : cn;
            return simple + "." + el.getMethodName();
        }
        StackTraceElement top = stack[0];
        int dot = top.getClassName().lastIndexOf('.');
        String simple = dot >= 0 ? top.getClassName().substring(dot + 1) : top.getClassName();
        return simple + "." + top.getMethodName();
    }

    public void shutdown() {
        watchdogRunning = false;
        Thread t = watchdogThread;
        if (t != null) {
            t.interrupt();
        }
    }

    public void recordAnimation(long nanos, int batchSize) {
        emaAnimMs = ema(emaAnimMs, nanos / 1_000_000.0);
        lastAnimBatch = batchSize;
    }

    public void recordSeparation(long nanos, int batchSize) {
        emaSepMs = ema(emaSepMs, nanos / 1_000_000.0);
        lastSepBatch = batchSize;
    }

    public void recordContacts(long nanos) {
        emaContactMs = ema(emaContactMs, nanos / 1_000_000.0);
    }

    public void recordModelLights(long nanos) {
        emaLightMs = ema(emaLightMs, nanos / 1_000_000.0);
    }

    public void recordBucketClassify(long nanos) {
        emaBucketMs = ema(emaBucketMs, nanos / 1_000_000.0);
    }

    public void recordChunkMapPass(long nanos, int chunksTaken, int waiting) {
        frameChunkNanos += nanos;
        lastChunksWaiting = waiting;
    }

    public void recordCellUpdate(long nanos) {
        frameCellNanos += nanos;
    }

    public void recordRenderSubmit(long nanos) {
        frameRenderNanos += nanos;
    }

    private static double ema(double prev, double val) {
        return prev == 0.0 ? val : (prev * 0.85 + val * 0.15);
    }

    public synchronized void refreshSnapshot(long nowNs, WorkerPool pool, SmartCacheManager caches) {
        long wallDeltaNs = Math.max(1L, nowNs - lastSampleWallNs);
        double wallDeltaSec = wallDeltaNs / 1_000_000_000.0;

        // Frame statistics
        int n = frameRingCount;
        double sumFrame = 0.0, sumMain = 0.0, maxFrame = 0.0;
        for (int i = 0; i < n; i++) {
            double f = frameTimesMs[i];
            sumFrame += f;
            sumMain += mainTimesMs[i];
            if (f > maxFrame) maxFrame = f;
            sortedBuf[i] = f;
        }
        double avgFrame = n > 0 ? sumFrame / n : 0.0;
        double avgMain = n > 0 ? sumMain / n : 0.0;
        // Adaptive spike detector: flags real MainThread work stalls (>25ms) or frame hitches
        // exceeding both 25ms and 1.55x the current cadence (prevents false spikes in 30-tick Viewpoint mode)
        double frameSpikeThresholdMs = Math.max(25.0, avgFrame * 1.55);
        int spikes = 0;
        for (int i = 0; i < n; i++) {
            if (mainTimesMs[i] > 25.0 || frameTimesMs[i] > frameSpikeThresholdMs) {
                spikes++;
            }
        }
        if (lastSpikeWallNs != 0L && (nowNs - lastSpikeWallNs) > SPIKE_HOTSPOT_TTL_NS) {
            lastSpikeHotspot = "none";
            lastSpikeWallNs = 0L;
        }
        double p99 = 0.0;
        if (n > 0) {
            Arrays.sort(sortedBuf, 0, n);
            p99 = sortedBuf[Math.min(n - 1, (int) Math.floor(n * 0.99))];
        }
        double fps = avgFrame > 0.001 ? (1000.0 / avgFrame) : 0.0;

        // Authentic per-thread CPU utilization:
        // - MainThread via ThreadMXBean OS CPU time
        // - Worker threads via exact nanosecond active work duration (eliminates Windows 15.6ms
        //   ThreadMXBean quantum staircase while remaining 100% real measured execution time),
        //   falling back to ThreadMXBean OS CPU% if execNanos is zero.
        double mainCpuPct = 0.0;
        long[] workerIds = pool != null ? pool.getWorkerThreadIds() : new long[0];
        long[] workerExecNow = pool != null ? pool.getWorkerExecNanosSnapshot() : new long[0];
        double[] workerCpuPct = new double[workerIds.length];
        if (lastWorkerCpuNs.length != workerIds.length) {
            lastWorkerCpuNs = new long[workerIds.length];
        }
        if (lastWorkerExecNsByWorker.length != workerExecNow.length) {
            lastWorkerExecNsByWorker = Arrays.copyOf(workerExecNow, workerExecNow.length);
        }

        if (cpuTimeSupported && mainThreadId > 0L) {
            long curMainCpu = threadBean.getThreadCpuTime(mainThreadId);
            if (curMainCpu >= 0L) {
                if (lastMainCpuNs > 0L && curMainCpu >= lastMainCpuNs) {
                    mainCpuPct = clampPct(((curMainCpu - lastMainCpuNs) * 100.0) / wallDeltaNs);
                }
                lastMainCpuNs = curMainCpu;
            }
        }

        for (int i = 0; i < workerIds.length; i++) {
            double osCpuPct = 0.0;
            if (cpuTimeSupported && workerIds[i] > 0L) {
                long curCpu = threadBean.getThreadCpuTime(workerIds[i]);
                if (curCpu >= 0L) {
                    if (lastWorkerCpuNs[i] > 0L && curCpu >= lastWorkerCpuNs[i]) {
                        osCpuPct = clampPct(((curCpu - lastWorkerCpuNs[i]) * 100.0) / wallDeltaNs);
                    }
                    lastWorkerCpuNs[i] = curCpu;
                }
            }
            double execPct = 0.0;
            if (i < workerExecNow.length) {
                long prevExec = lastWorkerExecNsByWorker[i];
                long curExec = workerExecNow[i];
                if (curExec >= prevExec) {
                    execPct = clampPct(((curExec - prevExec) * 100.0) / wallDeltaNs);
                }
                lastWorkerExecNsByWorker[i] = curExec;
            }
            workerCpuPct[i] = execPct > 0.0 ? execPct : osCpuPct;
        }

        // Worker pool throughput & exec/wait times
        long tasksNow = pool != null ? pool.getTotalTasksCompleted() : 0L;
        long execNow = pool != null ? pool.getTotalWorkerExecNanos() : 0L;
        long waitNow = pool != null ? pool.getTotalTaskWaitNanos() : 0L;
        long tasksDelta = Math.max(0L, tasksNow - lastTasksCompleted);
        long execDelta = Math.max(0L, execNow - lastWorkerExecNs);
        long waitDelta = Math.max(0L, waitNow - lastTaskWaitNs);
        double tasksPerSec = tasksDelta / wallDeltaSec;
        double avgTaskExecUs = tasksDelta > 0 ? (execDelta / 1000.0) / tasksDelta : 0.0;
        double avgTaskWaitUs = tasksDelta > 0 ? (waitDelta / 1000.0) / tasksDelta : 0.0;
        double workerMsPerFrame = framesInWindow > 0 ? (execDelta / 1_000_000.0) / framesInWindow : 0.0;
        lastTasksCompleted = tasksNow;
        lastWorkerExecNs = execNow;
        lastTaskWaitNs = waitNow;
        framesInWindow = 0L;

        // Live-interval cache hit rate (prevents early startup misses from pinning the rate forever)
        long hits = caches != null ? caches.getTotalHits() : 0L;
        long misses = caches != null ? caches.getTotalMisses() : 0L;
        long hitsDelta = Math.max(0L, hits - lastCacheHits);
        long missesDelta = Math.max(0L, misses - lastCacheMisses);
        lastCacheHits = hits;
        lastCacheMisses = misses;
        double hitRate;
        if (hitsDelta + missesDelta > 0L) {
            hitRate = (hitsDelta * 100.0) / (hitsDelta + missesDelta);
            lastIntervalCacheHitRatePct = hitRate;
        } else {
            hitRate = lastIntervalCacheHitRatePct;
        }

        // Memory & GC stats (separate STW pauses from concurrent Shenandoah/ZGC cycles!)
        MemoryUsage heap = memoryBean.getHeapMemoryUsage();
        long usedMb = heap.getUsed() / (1024L * 1024L);
        long maxMb = heap.getMax() > 0 ? heap.getMax() / (1024L * 1024L) : (Runtime.getRuntime().maxMemory() / (1024L * 1024L));

        long totalPauseCount = 0L;
        long totalPauseTime = 0L;
        long totalCycleTime = 0L;
        for (GarbageCollectorMXBean gc : gcBeans) {
            long c = gc.getCollectionCount();
            long t = gc.getCollectionTime();
            String name = gc.getName();
            boolean isConcurrentCycle = name != null && name.toLowerCase(Locale.ROOT).contains("cycle");
            if (isConcurrentCycle) {
                if (t > 0) totalCycleTime += t;
            } else {
                if (c > 0) totalPauseCount += c;
                if (t > 0) totalPauseTime += t;
            }
        }
        long gcCountDelta = lastGcPauseCount > 0 ? Math.max(0L, totalPauseCount - lastGcPauseCount) : 0L;
        long gcPauseDelta = lastGcPauseTimeMs > 0 ? Math.max(0L, totalPauseTime - lastGcPauseTimeMs) : 0L;
        long gcCycleDelta = lastGcCycleTimeMs > 0 ? Math.max(0L, totalCycleTime - lastGcCycleTimeMs) : 0L;
        lastGcPauseCount = totalPauseCount;
        lastGcPauseTimeMs = totalPauseTime;
        lastGcCycleTimeMs = totalCycleTime;
        lastSampleWallNs = nowNs;

        // MainThread phase breakdown
        double chunkMs = emaChunkMs;
        double cellExclChunkMs = Math.max(0.0, emaCellTotalMs - chunkMs);
        double renderMs = emaRenderMs;
        double otherMs = Math.max(0.0, avgMain - (chunkMs + cellExclChunkMs + renderMs));

        latestSnapshot = new Snapshot(
            fps, avgFrame, p99, maxFrame, spikes,
            avgMain, workerMsPerFrame,
            mainCpuPct, workerCpuPct,
            tasksPerSec, pool != null ? pool.getPendingAsyncTaskCount() : 0,
            avgTaskExecUs, avgTaskWaitUs,
            hitRate, hits, misses,
            usedMb, maxMb, gcCountDelta, gcPauseDelta, gcCycleDelta,
            emaAnimMs, emaSepMs, emaContactMs, emaLightMs, emaBucketMs,
            chunkMs, cellExclChunkMs, renderMs, otherMs, lastChunksWaiting,
            lastAnimBatch, lastSepBatch, animYieldedToViewpoint, lastSpikeHotspot,
            cpuTimeSupported
        );
    }

    private static double clampPct(double v) {
        return Math.max(0.0, Math.min(100.0, v));
    }

    public Snapshot getLatestSnapshot() {
        return latestSnapshot;
    }

    /**
     * Renders a compact multi-line dashboard formatted for in-game HUD or console logging.
     */
    public String formatDashboard() {
        Snapshot s = latestSnapshot;
        StringBuilder sb = new StringBuilder(640);
        sb.append("PROJECT ZOMBOID MULTICORE ENGINE (PZ4CPU v1.1.1)\n");
        sb.append(String.format(Locale.US, "FPS: %.1f (1%% Low: %.1f)  Spikes: %d\n", s.fps, s.onePercentLowFps, s.spikeCount));
        sb.append(String.format(Locale.US, "Main Thread:       %5.1f%%\n", s.mainThreadCpuPct));
        for (int i = 0; i < s.workerCpuPct.length; i++) {
            sb.append(String.format(Locale.US, "Worker %d:          %5.1f%%\n", i + 1, s.workerCpuPct[i]));
        }
        sb.append(String.format(Locale.US, "Tasks Completed:   %,.0f/s   Pending: %d\n", s.tasksPerSecond, s.pendingTasks));
        sb.append(String.format(Locale.US, "Main Thread Time:  %5.2f ms (Frame: %.2f ms, p99: %.2f ms)\n",
            s.mainThreadMs, s.avgFrameMs, s.p99FrameMs));
        sb.append(String.format(Locale.US, "Phases: Chunk %.2fms (q:%d) | Cell %.2fms | Render %.2fms | Other %.2fms\n",
            s.chunkMs, s.chunksWaiting, s.cellMs, s.renderMs, s.otherMs));
        sb.append(String.format(Locale.US, "Worker CPU Time:   %5.2f ms/frame\n", s.workerCpuMsPerFrame));
        String limiter = (s.mainThreadCpuPct >= 75.0 || (s.avgFrameMs > 0.1 && (s.mainThreadMs / s.avgFrameMs) >= 0.70))
            ? "CPU / MainThread"
            : "GPU / VRAM / FPS-Cap";
        sb.append(String.format(Locale.US, "Active Limiter:    %s\n", limiter));
        String animLabel = s.animYieldedToViewpoint
            ? "ViewpointPool"
            : String.format(Locale.US, "%.2fms (%d)", s.animMs, s.lastAnimBatch);
        sb.append(String.format(Locale.US, "Anim: %s | Sep: %.2fms (%d) | Ctc: %.2fms | Lgt: %.2fms\n",
            animLabel, s.sepMs, s.lastSepBatch, s.contactMs, s.lightMs));
        sb.append(String.format(Locale.US, "Top Spike (>25ms): %s\n", s.topSpikeHotspot));
        sb.append(String.format(Locale.US, "Cache Hit Rate:    %5.1f%% (%d/%d)\n", s.cacheHitRatePct, s.cacheHits, s.cacheHits + s.cacheMisses));
        sb.append(String.format(Locale.US, "Heap RAM:          %d / %d MB  STW GC: +%d (%dms) Conc: %dms",
            s.usedRamMb, s.maxRamMb, s.gcCountDelta, s.gcTimeMsDelta, s.gcConcurrentMsDelta));
        return sb.toString();
    }
}
