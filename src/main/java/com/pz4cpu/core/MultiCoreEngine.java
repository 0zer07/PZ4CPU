package com.pz4cpu.core;

import com.pz4cpu.cache.SmartCacheManager;
import com.pz4cpu.config.EngineConfig;
import com.pz4cpu.telemetry.BenchmarkRecorder;
import com.pz4cpu.telemetry.PerformanceMonitor;
import com.pz4cpu.workloads.anim.AnimReflectionBridge;
import com.pz4cpu.workloads.anim.ParallelAnimationEngine;
import com.pz4cpu.workloads.physics.FastContactResolver;
import com.pz4cpu.workloads.physics.ParallelSeparationEngine;
import com.pz4cpu.workloads.render.ParallelBucketClassifier;
import com.pz4cpu.workloads.render.ParallelModelLightEngine;
import com.pz4cpu.workloads.world.ChunkStreamPacer;
import zombie.core.Core;
import zombie.iso.LosUtil;

/**
 * Central coordinator for the Project Zomboid Multi-Core Performance Engine (PZ4CPU).
 *
 * Owns:
 * - Hardware-adaptive {@link EngineConfig}
 * - Dedicated {@link WorkerPool} (never saturates all logical threads; leaves room for Main/Render/Lighting/Pathfind/Audio)
 * - {@link DynamicTaskScheduler} (EMA-driven inline vs parallel vs async decision engine)
 * - {@link SmartCacheManager} (512 KB bounded, frame-invalidated primitive caches)
 * - {@link ThreadSafetyGuard} (per-feature circuit breakers with automatic vanilla fallback)
 * - {@link PerformanceMonitor} & {@link BenchmarkRecorder}
 * - All 4 real multi-core workload engines (Animation, Separation + Contacts, Model Lights + Buckets, LOS Cache)
 */
public final class MultiCoreEngine {

    private static volatile MultiCoreEngine INSTANCE;

    private final EngineConfig config;
    private final WorkerPool workerPool;
    private final DynamicTaskScheduler scheduler;
    private final SmartCacheManager caches;
    private final ThreadSafetyGuard guard;
    private final PerformanceMonitor monitor;
    private final BenchmarkRecorder benchmarkRecorder;

    private final ParallelAnimationEngine animationEngine;
    private final ParallelSeparationEngine separationEngine;
    private final FastContactResolver contactResolver;
    private final ParallelModelLightEngine modelLightEngine;
    private final ParallelBucketClassifier bucketClassifier;
    private final ChunkStreamPacer chunkStreamPacer;

    private volatile String detectedGameVersion = "unknown";
    private long frameCounter = 0L;
    private long lastTelemetryLogMs = 0L;

    public MultiCoreEngine(EngineConfig config) {
        this.config = config;
        int workers = config.resolveWorkerCount();
        this.workerPool = new WorkerPool(workers);
        this.scheduler = new DynamicTaskScheduler(config, workerPool);
        this.caches = new SmartCacheManager();
        this.guard = new ThreadSafetyGuard();
        this.monitor = new PerformanceMonitor();
        this.benchmarkRecorder = new BenchmarkRecorder();

        this.animationEngine = new ParallelAnimationEngine(config, scheduler, guard, monitor);
        this.separationEngine = new ParallelSeparationEngine(config, scheduler, caches, guard, monitor);
        this.contactResolver = new FastContactResolver(config, scheduler, guard, monitor);
        this.modelLightEngine = new ParallelModelLightEngine(config, scheduler, guard, monitor);
        this.bucketClassifier = new ParallelBucketClassifier(config, scheduler, caches, guard, monitor);
        this.chunkStreamPacer = new ChunkStreamPacer(config, caches, guard, monitor);
    }

    public static MultiCoreEngine get() {
        MultiCoreEngine inst = INSTANCE;
        if (inst == null) {
            synchronized (MultiCoreEngine.class) {
                inst = INSTANCE;
                if (inst == null) {
                    inst = new MultiCoreEngine(new EngineConfig());
                    INSTANCE = inst;
                }
            }
        }
        return inst;
    }

    public void initializeInGame() {
        detectGameVersionAndCapabilities();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                benchmarkRecorder.stop();
                workerPool.shutdown();
            } catch (Throwable ignored) {
            }
        }, "PZ4CPU-Shutdown"));
    }

    private void detectGameVersionAndCapabilities() {
        try {
            Core core = Core.getInstance();
            if (core != null && core.getVersion() != null) {
                detectedGameVersion = core.getVersion();
            }
        } catch (Throwable ignored) {
        }

        boolean animOk = AnimReflectionBridge.ensureInitialized();
        boolean lightOk = ParallelModelLightEngine.ensureHandles();
        boolean bucketOk = ParallelBucketClassifier.ensureHandles();

        if (!animOk) {
            guard.tripFeature(ThreadSafetyGuard.Feature.PARALLEL_ANIMATION,
                "Incompatible AnimationPlayer layout: " + AnimReflectionBridge.getInitError());
        }
        if (!lightOk) {
            guard.tripFeature(ThreadSafetyGuard.Feature.PARALLEL_MODEL_LIGHTS,
                "Incompatible ModelInstance$PlayerData layout");
        }
        if (!bucketOk) {
            guard.tripFeature(ThreadSafetyGuard.Feature.PARALLEL_BUCKETS,
                "Incompatible MovingObjectUpdateScheduler layout");
        }

        int logicalCpus = Runtime.getRuntime().availableProcessors();
        System.out.println("=================================================================");
        System.out.println("[PZ4CPU] Project Zomboid Multi-Core Performance Engine ACTIVE");
        System.out.println("[PZ4CPU] Game Version : " + detectedGameVersion);
        System.out.println("[PZ4CPU] Host Logical CPUs: " + logicalCpus + " | Worker Threads: " + workerPool.getWorkerCount()
            + " | Mode: " + config.getPerformanceMode());
        System.out.println("[PZ4CPU] Features     : Anim=" + (animOk && config.isParallelAnimation())
            + ", Sep=" + config.isParallelSeparation()
            + ", FastContacts=" + config.isFastContactResolver()
            + ", ModelLights=" + (lightOk && config.isParallelModelLights())
            + ", Buckets=" + (bucketOk && config.isParallelBucketClassification())
            + ", ChunkPacer=" + config.isChunkStreamPacer()
            + ", SmartCaches=" + (config.isSmartAdjacencyCache() || config.isSmartLosCache()));
        System.out.println("[PZ4CPU] Config File  : " + (config.getConfigFile() != null ? config.getConfigFile().getAbsolutePath() : "in-memory"));
        System.out.println("=================================================================");
    }

    /**
     * Called at the start of every {@code GameWindow.frameStep()} on MainThread.
     */
    public void onFrameBegin() {
        if (frameCounter == 0L) {
            guard.registerMainThread(Thread.currentThread());
        }
        frameCounter++;

        // Invalidate frame-scoped caches in O(1) (zero allocation!)
        caches.onNewFrame();

        // Check if world geometry invalidated LosUtil caches
        boolean[] cleared = LosUtil.cachecleared;
        if (cleared != null) {
            for (int i = 0; i < cleared.length; i++) {
                if (cleared[i]) {
                    caches.invalidateLos();
                    break;
                }
            }
        }

        if (config.isTelemetryEnabled()) {
            monitor.onFrameBegin();
        }

        // Periodically check config hot-reload (~every 4 seconds at 60fps)
        if ((frameCounter & 255L) == 0L) {
            if (config.reloadIfModified()) {
                applyRuntimeWorkerReconfig();
            }
        }
    }

    /**
     * Called at the end of every {@code GameWindow.frameStep()} on MainThread.
     */
    public void onFrameEnd() {
        if (config.isTelemetryEnabled()) {
            monitor.onFrameEnd(workerPool, caches, animationEngine.isYieldedToViewpoint());
            PerformanceMonitor.Snapshot snap = monitor.getLatestSnapshot();
            if (benchmarkRecorder.isRecording()) {
                benchmarkRecorder.tick(snap);
            }
            int logInterval = config.getTelemetryLogIntervalSeconds();
            if (logInterval > 0) {
                long now = System.currentTimeMillis();
                if (now - lastTelemetryLogMs >= logInterval * 1000L) {
                    lastTelemetryLogMs = now;
                    System.out.println("\n" + monitor.formatDashboard() + "\n");
                }
            }
        }
    }

    public void applyRuntimeWorkerReconfig() {
        int desired = config.resolveWorkerCount();
        if (desired != workerPool.getWorkerCount()) {
            workerPool.reconfigure(desired);
            System.out.println("[PZ4CPU] Reconfigured worker pool to " + desired + " threads.");
        }
    }

    public void shutdown() {
        benchmarkRecorder.stop();
        monitor.shutdown();
        workerPool.shutdown();
    }

    // Accessors
    public EngineConfig config() { return config; }
    public WorkerPool workerPool() { return workerPool; }
    public DynamicTaskScheduler scheduler() { return scheduler; }
    public SmartCacheManager caches() { return caches; }
    public ThreadSafetyGuard guard() { return guard; }
    public PerformanceMonitor monitor() { return monitor; }
    public BenchmarkRecorder benchmarkRecorder() { return benchmarkRecorder; }

    public ParallelAnimationEngine animation() { return animationEngine; }
    public ParallelSeparationEngine separation() { return separationEngine; }
    public FastContactResolver contacts() { return contactResolver; }
    public ParallelModelLightEngine modelLights() { return modelLightEngine; }
    public ParallelBucketClassifier buckets() { return bucketClassifier; }
    public ChunkStreamPacer chunkPacer() { return chunkStreamPacer; }
    public String getDetectedGameVersion() { return detectedGameVersion; }
}
