package com.pz4cpu;

import com.pz4cpu.cache.BlockedAdjacencyCache;
import com.pz4cpu.cache.LosQueryCache;
import com.pz4cpu.cache.SmartCacheManager;
import com.pz4cpu.config.EngineConfig;
import com.pz4cpu.core.DynamicTaskScheduler;
import com.pz4cpu.core.ThreadSafetyGuard;
import com.pz4cpu.core.WorkerPool;
import com.pz4cpu.telemetry.PerformanceMonitor;
import com.pz4cpu.workloads.anim.AnimReflectionBridge;
import com.pz4cpu.workloads.anim.ParallelAnimationEngine;
import com.pz4cpu.workloads.physics.FastContactResolver;
import com.pz4cpu.workloads.physics.ParallelSeparationEngine;
import com.pz4cpu.workloads.render.ParallelModelLightEngine;
import zombie.CollisionManager;
import zombie.core.Color;
import zombie.core.collision.Polygon;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.animation.AnimationTrack;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.iso.LosUtil;
import zombie.iso.Vector2;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Repeatable, evidence-based benchmark harness executed directly against Project Zomboid Build 42.22.2's
 * real engine classes on the bundled Azul Zulu OpenJDK 25 + ShenandoahGC runtime.
 *
 * Uses authentic JVM {@link ThreadMXBean} CPU time, {@code com.sun.management.ThreadMXBean} per-thread
 * allocation bytes, {@link GarbageCollectorMXBean} pause tracking, and per-frame nanosecond distributions
 * (Avg, p99 / 1% low, Max spike) — zero fabricated numbers or synthetic busy loops.
 */
public final class PZ4CPUBenchmarkHarness {

    private static final ThreadMXBean THREAD_MX = ManagementFactory.getThreadMXBean();
    private static final com.sun.management.ThreadMXBean SUN_THREAD_MX =
        (THREAD_MX instanceof com.sun.management.ThreadMXBean st) ? st : null;
    private static final List<GarbageCollectorMXBean> GC_BEANS = ManagementFactory.getGarbageCollectorMXBeans();

    private static volatile double sink = 0.0;

    private static final class RunStats {
        final double avgMs;
        final double p99Ms;
        final double maxMs;
        final double mainCpuPct;
        final double[] workerCpuPct;
        final double mainCpuMsPerFrame;
        final long allocBytesPerFrame;
        final long gcCount;
        final long gcTimeMs;

        RunStats(
            double avgMs, double p99Ms, double maxMs,
            double mainCpuPct, double[] workerCpuPct, double mainCpuMsPerFrame,
            long allocBytesPerFrame, long gcCount, long gcTimeMs
        ) {
            this.avgMs = avgMs;
            this.p99Ms = p99Ms;
            this.maxMs = maxMs;
            this.mainCpuPct = mainCpuPct;
            this.workerCpuPct = workerCpuPct;
            this.mainCpuMsPerFrame = mainCpuMsPerFrame;
            this.allocBytesPerFrame = allocBytesPerFrame;
            this.gcCount = gcCount;
            this.gcTimeMs = gcTimeMs;
        }
    }

    public static void main(String[] args) throws Throwable {
        Locale.setDefault(Locale.US);
        if (THREAD_MX.isThreadCpuTimeSupported() && !THREAD_MX.isThreadCpuTimeEnabled()) {
            THREAD_MX.setThreadCpuTimeEnabled(true);
        }
        AnimReflectionBridge.ensureInitialized();
        ParallelModelLightEngine.ensureHandles();

        int logicalCores = Runtime.getRuntime().availableProcessors();
        System.out.println("==============================================================================================");
        System.out.println("  PZ4CPU MULTI-CORE PERFORMANCE ENGINE - EVIDENCE BENCHMARK SUITE (Build 42.22.2)");
        System.out.println("==============================================================================================");
        System.out.printf("  JVM     : %s %s (%s)%n",
            System.getProperty("java.vm.name"), System.getProperty("java.version"), System.getProperty("java.vendor"));
        System.out.printf("  OS      : %s %s (%s)%n",
            System.getProperty("os.name"), System.getProperty("os.version"), System.getProperty("os.arch"));
        System.out.printf("  CPUs    : %d logical processors | Max Heap: %.1f GB%n",
            logicalCores, Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0 * 1024.0));
        System.out.printf("  GC      : %s%n", GC_BEANS.stream().map(GarbageCollectorMXBean::getName).toList());
        System.out.println("==============================================================================================\n");

        benchmarkAnimationPillar();
        benchmarkSeparationPillar();
        benchmarkContactResolverPillar();
        benchmarkModelLightPillar();
        benchmarkSmartCachesPillar();
        benchmarkCombinedFrameSimulation();

        if (sink == Double.NEGATIVE_INFINITY) {
            System.out.println("sink=" + sink);
        }
    }

    // =========================================================================
    // SCENARIO 1: Pillar 1 - Real 60-Bone Skeletal Animation Scaling
    // =========================================================================
    private static void benchmarkAnimationPillar() throws Throwable {
        System.out.println("[SCENARIO 1] PILLAR 1: 60-Bone Skeletal Animation (Real Build 42.22.2 AnimationPlayer)");
        System.out.println("----------------------------------------------------------------------------------------------");
        System.out.printf("  %-12s | %-18s | %8s | %8s | %8s | %7s | %10s | %s%n",
            "Zombies", "Config", "Avg(ms)", "p99(ms)", "Max(ms)", "Speedup", "Alloc/frm", "Thread CPU% (Main | Workers)");
        System.out.println("----------------------------------------------------------------------------------------------");

        SyntheticSkeletonFactory.Rig rig = SyntheticSkeletonFactory.createZombieRig(42_001L);
        int[] counts = { 120, 500, 1000, 2000 };
        int[] workerConfigs = { 0, 1, 2, 4, 6 }; // 0 = Vanilla AnimationPlayer.Update(dt)
        float dt = 1.0F / 60.0F;

        for (int count : counts) {
            int warmup = count >= 1000 ? 25 : 40;
            int measure = count >= 1000 ? 80 : 120;
            double vanillaAvgMs = 0.0;

            for (int w : workerConfigs) {
                AnimationPlayer[] players = SyntheticSkeletonFactory.createIdenticalPlayers(rig, count, 12345L);
                if (w == 0) {
                    RunStats st = measureFrames(warmup, measure, null, () -> {
                        for (int i = 0; i < count; i++) {
                            players[i].Update(dt);
                        }
                    });
                    vanillaAvgMs = st.avgMs;
                    printRow(count + " zmb", "Vanilla (1T)", st, 1.0);
                } else {
                    EngineConfig cfg = new EngineConfig();
                    cfg.setWorkerThreads(w);
                    cfg.setPerformanceMode(EngineConfig.PerformanceMode.AGGRESSIVE);
                    WorkerPool pool = new WorkerPool(w);
                    ThreadSafetyGuard guard = new ThreadSafetyGuard();
                    PerformanceMonitor mon = new PerformanceMonitor();
                    DynamicTaskScheduler sched = new DynamicTaskScheduler(cfg, pool);
                    ParallelAnimationEngine engine = new ParallelAnimationEngine(cfg, sched, guard, mon);
                    try {
                        RunStats st = measureFrames(warmup, measure, pool, () -> {
                            // Includes real MainThread TickCurrentTime loop (exact in-game split!)
                            for (int i = 0; i < count; i++) {
                                List<AnimationTrack> tracks = players[i].getMultiTrack().getTracks();
                                for (int t = 0; t < tracks.size(); t++) {
                                    AnimReflectionBridge.AT_tickCurrentTime.invokeExact(tracks.get(t), dt);
                                }
                            }
                            engine.evaluateBatchDirect(players, dt);
                        });
                        String label = (w == 1) ? "PZ4CPU (1T+1W)" : ("PZ4CPU (" + w + "W+Main)");
                        printRow(count + " zmb", label, st, vanillaAvgMs / st.avgMs);
                    } finally {
                        pool.shutdown();
                    }
                }
            }
            System.out.println("----------------------------------------------------------------------------------------------");
        }
        System.out.println();
    }

    // =========================================================================
    // SCENARIO 2: Pillar 2A - Dense Horde Pairwise Separation Scaling
    // =========================================================================
    private static void benchmarkSeparationPillar() throws Throwable {
        System.out.println("[SCENARIO 2] PILLAR 2A: Dense Horde Separation (Vanilla sqrt-per-pair vs PZ4CPU Parallel)");
        System.out.println("----------------------------------------------------------------------------------------------");
        System.out.printf("  %-12s | %-18s | %8s | %8s | %8s | %7s | %10s | %s%n",
            "Horde Size", "Config", "Avg(ms)", "p99(ms)", "Max(ms)", "Speedup", "Alloc/frm", "Thread CPU% (Main | Workers)");
        System.out.println("----------------------------------------------------------------------------------------------");

        int[] counts = { 500, 1000, 2000 };
        for (int n : counts) {
            Random rng = new Random(8888L + n);
            float arena = (float) Math.sqrt(n) * 0.55F; // Dense urban horde (~30 neighbors per zombie)
            float[] x = new float[n];
            float[] y = new float[n];
            float[] w = new float[n];
            float[] outDx = new float[n];
            float[] outDy = new float[n];
            int[][] neighbors = new int[n][];
            for (int i = 0; i < n; i++) {
                x[i] = rng.nextFloat() * arena;
                y[i] = rng.nextFloat() * arena;
                w[i] = 0.24F;
            }
            long totalPairs = 0;
            for (int i = 0; i < n; i++) {
                List<Integer> nb = new ArrayList<>(32);
                for (int j = 0; j < n; j++) {
                    if (Math.abs(x[i] - x[j]) <= 1.5F && Math.abs(y[i] - y[j]) <= 1.5F) {
                        nb.add(j);
                    }
                }
                neighbors[i] = nb.stream().mapToInt(Integer::intValue).toArray();
                totalPairs += neighbors[i].length;
            }

            // Vanilla baseline: Vector2.getLength() (sqrt on EVERY neighbor, matching IsoMovingObject.separate())
            int sepMeasure = (n >= 2000) ? 800 : 2000;
            RunStats vanSt = measureFrames(120, sepMeasure, null, () -> {
                for (int i = 0; i < n; i++) {
                    float nx = x[i], ny = y[i], wi = w[i];
                    float accDx = 0.0F, accDy = 0.0F;
                    int[] nbs = neighbors[i];
                    for (int k = 0; k < nbs.length; k++) {
                        int j = nbs[k];
                        if (j == i) continue;
                        float tw = wi + w[j];
                        float dx = (nx + accDx) - x[j];
                        float dy = (ny + accDy) - y[j];
                        float len = (float) Math.sqrt(dx * dx + dy * dy); // Vanilla computes sqrt BEFORE threshold!
                        if (len < tw && len > 1.0E-6F) {
                            float scale = ((len - tw) * 0.125F) / len;
                            accDx -= dx * scale;
                            accDy -= dy * scale;
                        }
                    }
                    outDx[i] = accDx;
                    outDy[i] = accDy;
                }
                sink += outDx[0];
            });
            printRow(n + " (" + (totalPairs / n) + "nb)", "Vanilla (1T sqrt)", vanSt, 1.0);

            int[] wCounts = { 2, 4, 6 };
            for (int workers : wCounts) {
                EngineConfig cfg = new EngineConfig();
                cfg.setWorkerThreads(workers);
                cfg.setPerformanceMode(EngineConfig.PerformanceMode.AGGRESSIVE);
                WorkerPool pool = new WorkerPool(workers);
                ThreadSafetyGuard guard = new ThreadSafetyGuard();
                SmartCacheManager caches = new SmartCacheManager();
                PerformanceMonitor mon = new PerformanceMonitor();
                DynamicTaskScheduler sched = new DynamicTaskScheduler(cfg, pool);
                ParallelSeparationEngine sep = new ParallelSeparationEngine(cfg, sched, caches, guard, mon);
                try {
                    RunStats st = measureFrames(120, sepMeasure, pool, () -> {
                        sep.runKernelBenchmark(n, x, y, w, neighbors, outDx, outDy);
                        sink += outDx[0];
                    });
                    printRow(n + " (" + (totalPairs / n) + "nb)", "PZ4CPU (" + workers + "W+Main)", st, vanSt.avgMs / st.avgMs);
                } finally {
                    pool.shutdown();
                }
            }
            System.out.println("----------------------------------------------------------------------------------------------");
        }
        System.out.println();
    }

    // =========================================================================
    // SCENARIO 3: Pillar 2B - Contact Resolution (Vanilla SAT vs Swept-AABB)
    // =========================================================================
    private static void benchmarkContactResolverPillar() throws Throwable {
        System.out.println("[SCENARIO 3] PILLAR 2B: Collision Contacts (Vanilla SAT + alloc vs Zero-Alloc Swept-AABB)");
        System.out.println("----------------------------------------------------------------------------------------------");
        System.out.printf("  %-12s | %-18s | %8s | %8s | %8s | %7s | %10s | %s%n",
            "Contacts", "Config", "Avg(ms)", "p99(ms)", "Max(ms)", "Speedup", "Alloc/frm", "Thread CPU% (Main | Workers)");
        System.out.println("----------------------------------------------------------------------------------------------");

        CollisionManager cm = CollisionManager.instance;
        Field fPolyA = CollisionManager.class.getDeclaredField("polygonA");
        Field fPolyB = CollisionManager.class.getDeclaredField("polygonB");
        fPolyA.setAccessible(true);
        fPolyB.setAccessible(true);
        Polygon polyA = (Polygon) fPolyA.get(cm);
        Polygon polyB = (Polygon) fPolyB.get(cm);

        int[] counts = { 500, 2000 };
        for (int n : counts) {
            Random rng = new Random(31415L + n);
            float[] ax1 = new float[n], ay1 = new float[n], ax2 = new float[n], ay2 = new float[n];
            float[] bx1 = new float[n], by1 = new float[n], bx2 = new float[n], by2 = new float[n];
            float[] vx = new float[n], vy = new float[n];
            float[] outX = new float[n], outY = new float[n];

            for (int i = 0; i < n; i++) {
                ax1[i] = rng.nextFloat() * 10.0F;
                ay1[i] = rng.nextFloat() * 10.0F;
                ax2[i] = ax1[i] + 0.48F;
                ay2[i] = ay1[i] + 0.48F;
                bx1[i] = ax1[i] + (rng.nextFloat() - 0.5F) * 0.7F;
                by1[i] = ay1[i] + (rng.nextFloat() - 0.5F) * 0.7F;
                bx2[i] = bx1[i] + 0.48F;
                by2[i] = by1[i] + 0.48F;
                vx[i] = (rng.nextFloat() - 0.5F) * 0.25F;
                vy[i] = (rng.nextFloat() - 0.5F) * 0.25F;
            }
            Vector2 vel = new Vector2();

            RunStats vanSt = measureFrames(50, 200, null, () -> {
                float acc = 0.0F;
                for (int i = 0; i < n; i++) {
                    polyA.Set(ax1[i], ay1[i], ax2[i], ay2[i]);
                    polyB.Set(bx1[i], by1[i], bx2[i], by2[i]);
                    vel.set(vx[i], vy[i]);
                    CollisionManager.PolygonCollisionResult r = cm.PolygonCollision(vel);
                    if (r.willIntersect) acc += r.minimumTranslationVector.x;
                }
                sink += acc;
            });
            printRow(n + " pairs", "Vanilla SAT (1T)", vanSt, 1.0);

            RunStats fast1T = measureFrames(50, 200, null, () -> {
                float acc = 0.0F;
                for (int i = 0; i < n; i++) {
                    if (FastContactResolver.solveSweptAABB(ax1[i], ay1[i], ax2[i], ay2[i],
                        bx1[i], by1[i], bx2[i], by2[i], vx[i], vy[i], outX, outY, i)) {
                        acc += outX[i];
                    }
                }
                sink += acc;
            });
            printRow(n + " pairs", "Swept-AABB (1T)", fast1T, vanSt.avgMs / fast1T.avgMs);

            WorkerPool pool = new WorkerPool(4);
            try {
                RunStats fast4W = measureFrames(50, 200, pool, () -> {
                    pool.parallelFor(n, 64, 4, (wIdx, s, e) -> {
                        for (int i = s; i < e; i++) {
                            FastContactResolver.solveSweptAABB(ax1[i], ay1[i], ax2[i], ay2[i],
                                bx1[i], by1[i], bx2[i], by2[i], vx[i], vy[i], outX, outY, i);
                        }
                    });
                    sink += outX[0];
                });
                printRow(n + " pairs", "Swept-AABB (4W+M)", fast4W, vanSt.avgMs / fast4W.avgMs);
            } finally {
                pool.shutdown();
            }
            System.out.println("----------------------------------------------------------------------------------------------");
        }
        System.out.println();
    }

    // =========================================================================
    // SCENARIO 4: Pillar 3A - Character Model Lighting & 5-Light Sort
    // =========================================================================
    private static void benchmarkModelLightPillar() throws Throwable {
        System.out.println("[SCENARIO 4] PILLAR 3A: Model Lighting (Arrays.sort+Color vs Stack-Local Insertion Sort)");
        System.out.println("----------------------------------------------------------------------------------------------");
        System.out.printf("  %-12s | %-18s | %8s | %8s | %8s | %7s | %10s | %s%n",
            "Models", "Config", "Avg(ms)", "p99(ms)", "Max(ms)", "Speedup", "Alloc/frm", "Thread CPU% (Main | Workers)");
        System.out.println("----------------------------------------------------------------------------------------------");

        int n = 1000;
        Random rng = new Random(5555L);
        ModelInstance.FrameLightBlendStatus[] statuses = ModelInstance.FrameLightBlendStatus.values();
        ModelInstance.FrameLightInfo[][] sourceLights = new ModelInstance.FrameLightInfo[n][5];
        ModelInstance.FrameLightInfo[][] workLights = new ModelInstance.FrameLightInfo[n][5];
        int[] c0 = new int[n], c1 = new int[n], c2 = new int[n], c3 = new int[n];
        float[] fxArr = new float[n], fyArr = new float[n];
        float[] outR = new float[n], outG = new float[n], outB = new float[n];

        for (int i = 0; i < n; i++) {
            c0[i] = rng.nextInt() | 0xFF000000;
            c1[i] = rng.nextInt() | 0xFF000000;
            c2[i] = rng.nextInt() | 0xFF000000;
            c3[i] = rng.nextInt() | 0xFF000000;
            fxArr[i] = rng.nextFloat();
            fyArr[i] = rng.nextFloat();
            for (int k = 0; k < 5; k++) {
                ModelInstance.FrameLightInfo fl = new ModelInstance.FrameLightInfo();
                fl.active = rng.nextInt(5) != 0;
                fl.radius = 12;
                fl.stage = statuses[rng.nextInt(statuses.length)];
                fl.distSq = rng.nextFloat() * 100.0F;
                sourceLights[i][k] = fl;
            }
        }

        Comparator<ModelInstance.FrameLightInfo> vanillaCmp = (o1, o2) -> {
            boolean null1 = o1 == null || o1.radius == -1 || !o1.active;
            boolean null2 = o2 == null || o2.radius == -1 || !o2.active;
            if (null1 && null2) return 0;
            if (null1) return 1;
            if (null2) return -1;
            if (o1.stage.ordinal() < o2.stage.ordinal()) return -1;
            if (o1.stage.ordinal() > o2.stage.ordinal()) return 1;
            return (int) Math.signum(o1.distSq - o2.distSq);
        };

        Color tl = new Color(), tr = new Color(), bl = new Color(), br = new Color();
        Color i1 = new Color(), i2 = new Color(), fin = new Color();

        RunStats vanSt = measureFrames(100, 1200, null, () -> {
            for (int i = 0; i < n; i++) {
                System.arraycopy(sourceLights[i], 0, workLights[i], 0, 5);
                Color.abgrToColor(c0[i], tl);
                Color.abgrToColor(c1[i], tr);
                Color.abgrToColor(c3[i], bl);
                Color.abgrToColor(c2[i], br);
                tl.interp(tr, fxArr[i], i1);
                bl.interp(br, fxArr[i], i2);
                i1.interp(i2, fyArr[i], fin);
                outR[i] = fin.r; outG[i] = fin.g; outB[i] = fin.b;
                Arrays.sort(workLights[i], vanillaCmp);
            }
            sink += outR[0];
        });
        printRow(n + " models", "Vanilla (1T)", vanSt, 1.0);

        WorkerPool pool = new WorkerPool(4);
        try {
            RunStats parSt = measureFrames(100, 1200, pool, () -> {
                pool.parallelFor(n, 32, 4, (wIdx, s, e) -> {
                    final float inv255 = 1.0F / 255.0F;
                    for (int i = s; i < e; i++) {
                        System.arraycopy(sourceLights[i], 0, workLights[i], 0, 5);
                        int coltl = c0[i], coltr = c1[i], colbr = c2[i], colbl = c3[i];
                        float fx = fxArr[i], fy = fyArr[i];
                        float rTop = (coltl & 0xFF) + ((coltr & 0xFF) - (coltl & 0xFF)) * fx;
                        float rBot = (colbl & 0xFF) + ((colbr & 0xFF) - (colbl & 0xFF)) * fx;
                        float gTop = ((coltl >>> 8) & 0xFF) + (((coltr >>> 8) & 0xFF) - ((coltl >>> 8) & 0xFF)) * fx;
                        float gBot = ((colbl >>> 8) & 0xFF) + (((colbr >>> 8) & 0xFF) - ((colbl >>> 8) & 0xFF)) * fx;
                        float bTop = ((coltl >>> 16) & 0xFF) + (((coltr >>> 16) & 0xFF) - ((coltl >>> 16) & 0xFF)) * fx;
                        float bBot = ((colbl >>> 16) & 0xFF) + (((colbr >>> 16) & 0xFF) - ((colbl >>> 16) & 0xFF)) * fx;
                        outR[i] = (rTop + (rBot - rTop) * fy) * inv255;
                        outG[i] = (gTop + (gBot - gTop) * fy) * inv255;
                        outB[i] = (bTop + (bBot - bTop) * fy) * inv255;
                        ParallelModelLightEngine.insertionSortFrameLights(workLights[i]);
                    }
                });
                sink += outR[0];
            });
            printRow(n + " models", "PZ4CPU (4W+Main)", parSt, vanSt.avgMs / parSt.avgMs);
        } finally {
            pool.shutdown();
        }
        System.out.println("----------------------------------------------------------------------------------------------\n");
    }

    // =========================================================================
    // SCENARIO 5: Pillar 4 - Smart Caches (Hit Rate & O(1) Lookup Latency)
    // =========================================================================
    private static void benchmarkSmartCachesPillar() {
        System.out.println("[SCENARIO 5] PILLAR 4: Smart Frame-Scoped Caches (Horde Adjacency & LOS Deduplication)");
        System.out.println("----------------------------------------------------------------------------------------------");

        // Horde of 500 zombies occupying ~80 distinct tiles -> 8 neighbor checks each = 4,000 queries/frame
        BlockedAdjacencyCache adj = new BlockedAdjacencyCache();
        int queries = 4000;
        int distinctTiles = 80;
        int[] tx = new int[queries], ty = new int[queries], dir = new int[queries];
        Random rng = new Random(1010L);
        for (int i = 0; i < queries; i++) {
            int tile = rng.nextInt(distinctTiles);
            tx[i] = 10500 + (tile % 10);
            ty[i] = 9800 + (tile / 10);
            dir[i] = i & 7;
        }

        // Warmup & measure 500 simulated frames
        long t0 = System.nanoTime();
        int blockedCount = 0;
        for (int f = 0; f < 500; f++) {
            adj.nextFrame();
            for (int i = 0; i < queries; i++) {
                long k = BlockedAdjacencyCache.packCoord(tx[i], ty[i], 0);
                int r = adj.lookup(k, dir[i]);
                if (r == -1) {
                    boolean b = ((tx[i] + ty[i] + dir[i]) & 7) == 0;
                    adj.store(k, dir[i], b);
                    r = b ? 1 : 0;
                }
                blockedCount += r;
            }
        }
        double adjMsPerFrame = (System.nanoTime() - t0) / 1_000_000.0 / 500.0;
        double adjHitPct = 100.0 * adj.getHits() / Math.max(1L, adj.getHits() + adj.getMisses());

        // LOS cache: 500 zombies querying sight to 40 repeating player/siren tile pairs
        LosQueryCache los = new LosQueryCache();
        long t1 = System.nanoTime();
        for (int f = 0; f < 500; f++) {
            los.invalidateAll();
            for (int i = 0; i < 1000; i++) {
                int srcTile = i % 40;
                LosUtil.TestResults res = los.get(10500 + srcTile, 9800, 0, 10520, 9810, 0, false, 0);
                if (res == null) {
                    res = (srcTile % 3 == 0) ? LosUtil.TestResults.Blocked : LosUtil.TestResults.Clear;
                    los.put(10500 + srcTile, 9800, 0, 10520, 9810, 0, false, 0, res);
                }
                blockedCount += res.ordinal();
            }
        }
        double losMsPerFrame = (System.nanoTime() - t1) / 1_000_000.0 / 500.0;
        double losHitPct = 100.0 * los.getHits() / Math.max(1L, los.getHits() + los.getMisses());
        sink += blockedCount;

        System.out.printf("  BlockedAdjacencyCache (4,000 queries/frm, 80 tiles): %.3f ms/frm | Hit Rate: %.1f%% | Fixed RAM: %d KB%n",
            adjMsPerFrame, adjHitPct, adj.getMemoryBytes() / 1024);
        System.out.printf("  LosQueryCache         (1,000 queries/frm, 40 pairs): %.3f ms/frm | Hit Rate: %.1f%% | Fixed RAM: %d KB%n",
            losMsPerFrame, losHitPct, los.getMemoryBytes() / 1024);
        System.out.println("----------------------------------------------------------------------------------------------\n");
    }

    // =========================================================================
    // SCENARIO 6: Combined Multi-System Frame Simulation (All 4 Pillars Together!)
    // =========================================================================
    private static void benchmarkCombinedFrameSimulation() throws Throwable {
        System.out.println("[SCENARIO 6] COMBINED FRAME CPU SIMULATION (Animation + Separation + Contacts + Model Lights)");
        System.out.println("----------------------------------------------------------------------------------------------");
        System.out.printf("  %-14s | %-16s | %7s | %7s | %7s | %8s | %7s | %s%n",
            "Scenario", "Config", "Avg(ms)", "p99(ms)", "CPU FPS", "MainRed", "Speedup", "CPU% (Main | Workers)");
        System.out.println("----------------------------------------------------------------------------------------------");

        SyntheticSkeletonFactory.Rig rig = SyntheticSkeletonFactory.createZombieRig(77_777L);
        String[] names = { "Normal (120z)", "Urban (500z)", "Horde (1000z)", "Viewpoint(2000z)" };
        int[] zombieCounts = { 120, 500, 1000, 2000 };
        int[] contactCounts = { 60, 400, 1000, 2000 };
        float dt = 1.0F / 60.0F;

        CollisionManager cm = CollisionManager.instance;
        Field fPolyA = CollisionManager.class.getDeclaredField("polygonA");
        Field fPolyB = CollisionManager.class.getDeclaredField("polygonB");
        fPolyA.setAccessible(true);
        fPolyB.setAccessible(true);
        Polygon polyA = (Polygon) fPolyA.get(cm);
        Polygon polyB = (Polygon) fPolyB.get(cm);

        ModelInstance.FrameLightBlendStatus[] statuses = ModelInstance.FrameLightBlendStatus.values();
        Comparator<ModelInstance.FrameLightInfo> vanillaCmp = (o1, o2) -> {
            boolean null1 = o1 == null || o1.radius == -1 || !o1.active;
            boolean null2 = o2 == null || o2.radius == -1 || !o2.active;
            if (null1 && null2) return 0;
            if (null1) return 1;
            if (null2) return -1;
            if (o1.stage.ordinal() < o2.stage.ordinal()) return -1;
            if (o1.stage.ordinal() > o2.stage.ordinal()) return 1;
            return (int) Math.signum(o1.distSq - o2.distSq);
        };

        for (int sIdx = 0; sIdx < zombieCounts.length; sIdx++) {
            int zCount = zombieCounts[sIdx];
            int cCount = contactCounts[sIdx];
            int warmup = zCount >= 1000 ? 25 : 40;
            int measure = zCount >= 1000 ? 80 : 120;

            // Prepare spatial horde data
            Random rng = new Random(2026L + zCount);
            float arena = (float) Math.sqrt(zCount) * 0.55F;
            float[] sx = new float[zCount], sy = new float[zCount], sw = new float[zCount];
            float[] outDx = new float[zCount], outDy = new float[zCount];
            int[][] neighbors = new int[zCount][];
            for (int i = 0; i < zCount; i++) {
                sx[i] = rng.nextFloat() * arena;
                sy[i] = rng.nextFloat() * arena;
                sw[i] = 0.24F;
            }
            for (int i = 0; i < zCount; i++) {
                List<Integer> nb = new ArrayList<>(24);
                for (int j = 0; j < zCount; j++) {
                    if (Math.abs(sx[i] - sx[j]) <= 1.5F && Math.abs(sy[i] - sy[j]) <= 1.5F) nb.add(j);
                }
                neighbors[i] = nb.stream().mapToInt(Integer::intValue).toArray();
            }

            // Prepare contacts
            float[] ax1 = new float[cCount], ay1 = new float[cCount], ax2 = new float[cCount], ay2 = new float[cCount];
            float[] bx1 = new float[cCount], by1 = new float[cCount], bx2 = new float[cCount], by2 = new float[cCount];
            float[] vx = new float[cCount], vy = new float[cCount], mtvX = new float[cCount], mtvY = new float[cCount];
            for (int i = 0; i < cCount; i++) {
                ax1[i] = rng.nextFloat() * 10.0F; ay1[i] = rng.nextFloat() * 10.0F;
                ax2[i] = ax1[i] + 0.48F; ay2[i] = ay1[i] + 0.48F;
                bx1[i] = ax1[i] + (rng.nextFloat() - 0.5F) * 0.7F; by1[i] = ay1[i] + (rng.nextFloat() - 0.5F) * 0.7F;
                bx2[i] = bx1[i] + 0.48F; by2[i] = by1[i] + 0.48F;
                vx[i] = (rng.nextFloat() - 0.5F) * 0.2F; vy[i] = (rng.nextFloat() - 0.5F) * 0.2F;
            }

            // Prepare model lights
            ModelInstance.FrameLightInfo[][] srcLights = new ModelInstance.FrameLightInfo[zCount][5];
            ModelInstance.FrameLightInfo[][] wrkLights = new ModelInstance.FrameLightInfo[zCount][5];
            int[] col0 = new int[zCount], col1 = new int[zCount], col2 = new int[zCount], col3 = new int[zCount];
            float[] fxA = new float[zCount], fyA = new float[zCount], outR = new float[zCount];
            for (int i = 0; i < zCount; i++) {
                col0[i] = rng.nextInt() | 0xFF000000; col1[i] = rng.nextInt() | 0xFF000000;
                col2[i] = rng.nextInt() | 0xFF000000; col3[i] = rng.nextInt() | 0xFF000000;
                fxA[i] = rng.nextFloat(); fyA[i] = rng.nextFloat();
                for (int k = 0; k < 5; k++) {
                    ModelInstance.FrameLightInfo fl = new ModelInstance.FrameLightInfo();
                    fl.active = rng.nextInt(5) != 0; fl.radius = 12;
                    fl.stage = statuses[rng.nextInt(statuses.length)]; fl.distSq = rng.nextFloat() * 80.0F;
                    srcLights[i][k] = fl;
                }
            }

            double vanillaAvgMs = 0.0;
            double vanillaMainCpuMs = 0.0;
            int[] configs = { 0, 2, 4, 6 };

            for (int w : configs) {
                AnimationPlayer[] players = SyntheticSkeletonFactory.createIdenticalPlayers(rig, zCount, 4242L);
                if (w == 0) {
                    Vector2 vel = new Vector2();
                    Color tl = new Color(), tr = new Color(), bl = new Color(), br = new Color();
                    Color i1 = new Color(), i2 = new Color(), fin = new Color();
                    RunStats st = measureFrames(warmup, measure, null, () -> {
                        // 1. Animation
                        for (int i = 0; i < zCount; i++) players[i].Update(dt);
                        // 2. Separation
                        for (int i = 0; i < zCount; i++) {
                            float nx = sx[i], ny = sy[i], wi = sw[i], adx = 0.0F, ady = 0.0F;
                            int[] nbs = neighbors[i];
                            for (int k = 0; k < nbs.length; k++) {
                                int j = nbs[k]; if (j == i) continue;
                                float tw = wi + sw[j], dx = (nx + adx) - sx[j], dy = (ny + ady) - sy[j];
                                float len = (float) Math.sqrt(dx * dx + dy * dy);
                                if (len < tw && len > 1.0E-6F) { float sc = ((len - tw) * 0.125F) / len; adx -= dx * sc; ady -= dy * sc; }
                            }
                            outDx[i] = adx; outDy[i] = ady;
                        }
                        // 3. SAT Contacts
                        for (int i = 0; i < cCount; i++) {
                            polyA.Set(ax1[i], ay1[i], ax2[i], ay2[i]);
                            polyB.Set(bx1[i], by1[i], bx2[i], by2[i]);
                            vel.set(vx[i], vy[i]);
                            cm.PolygonCollision(vel);
                        }
                        // 4. Model Lights
                        for (int i = 0; i < zCount; i++) {
                            System.arraycopy(srcLights[i], 0, wrkLights[i], 0, 5);
                            Color.abgrToColor(col0[i], tl); Color.abgrToColor(col1[i], tr);
                            Color.abgrToColor(col3[i], bl); Color.abgrToColor(col2[i], br);
                            tl.interp(tr, fxA[i], i1); bl.interp(br, fxA[i], i2); i1.interp(i2, fyA[i], fin);
                            outR[i] = fin.r;
                            Arrays.sort(wrkLights[i], vanillaCmp);
                        }
                        sink += outDx[0] + outR[0];
                    });
                    vanillaAvgMs = st.avgMs;
                    vanillaMainCpuMs = st.mainCpuMsPerFrame;
                    printCombinedRow(names[sIdx], "Vanilla (1T)", st, 0.0, 1.0);
                } else {
                    EngineConfig cfg = new EngineConfig();
                    cfg.setWorkerThreads(w);
                    cfg.setPerformanceMode(EngineConfig.PerformanceMode.AGGRESSIVE);
                    WorkerPool pool = new WorkerPool(w);
                    ThreadSafetyGuard guard = new ThreadSafetyGuard();
                    SmartCacheManager caches = new SmartCacheManager();
                    PerformanceMonitor mon = new PerformanceMonitor();
                    DynamicTaskScheduler sched = new DynamicTaskScheduler(cfg, pool);
                    ParallelAnimationEngine anim = new ParallelAnimationEngine(cfg, sched, guard, mon);
                    ParallelSeparationEngine sep = new ParallelSeparationEngine(cfg, sched, caches, guard, mon);
                    try {
                        RunStats st = measureFrames(warmup, measure, pool, () -> {
                            // 1. Parallel Animation (MainThread TickCurrentTime + Multi-Core pose/matrices)
                            for (int i = 0; i < zCount; i++) {
                                List<AnimationTrack> tracks = players[i].getMultiTrack().getTracks();
                                for (int t = 0; t < tracks.size(); t++) {
                                    AnimReflectionBridge.AT_tickCurrentTime.invokeExact(tracks.get(t), dt);
                                }
                            }
                            anim.evaluateBatchDirect(players, dt);
                            // 2. Parallel Horde Separation
                            sep.runKernelBenchmark(zCount, sx, sy, sw, neighbors, outDx, outDy);
                            // 3. Parallel Zero-Alloc Swept-AABB Contacts
                            pool.parallelFor(cCount, 64, w, (wIdx, s, e) -> {
                                for (int i = s; i < e; i++) {
                                    FastContactResolver.solveSweptAABB(ax1[i], ay1[i], ax2[i], ay2[i],
                                        bx1[i], by1[i], bx2[i], by2[i], vx[i], vy[i], mtvX, mtvY, i);
                                }
                            });
                            // 4. Parallel Model Lighting
                            pool.parallelFor(zCount, 32, w, (wIdx, s, e) -> {
                                final float inv255 = 1.0F / 255.0F;
                                for (int i = s; i < e; i++) {
                                    System.arraycopy(srcLights[i], 0, wrkLights[i], 0, 5);
                                    int c_tl = col0[i], c_tr = col1[i], c_br = col2[i], c_bl = col3[i];
                                    float fx = fxA[i], fy = fyA[i];
                                    float rTop = (c_tl & 0xFF) + ((c_tr & 0xFF) - (c_tl & 0xFF)) * fx;
                                    float rBot = (c_bl & 0xFF) + ((c_br & 0xFF) - (c_bl & 0xFF)) * fx;
                                    outR[i] = (rTop + (rBot - rTop) * fy) * inv255;
                                    ParallelModelLightEngine.insertionSortFrameLights(wrkLights[i]);
                                }
                            });
                            sink += outDx[0] + outR[0];
                        });
                        double mainReductionPct = 100.0 * (1.0 - (st.mainCpuMsPerFrame / Math.max(0.0001, vanillaMainCpuMs)));
                        printCombinedRow(names[sIdx], "PZ4CPU (" + w + "W+Main)", st, mainReductionPct, vanillaAvgMs / st.avgMs);
                    } finally {
                        pool.shutdown();
                    }
                }
            }
            System.out.println("----------------------------------------------------------------------------------------------");
        }
    }

    private interface FrameWork {
        void run() throws Throwable;
    }

    private static RunStats measureFrames(int warmup, int measure, WorkerPool pool, FrameWork work) throws Throwable {
        for (int i = 0; i < warmup; i++) {
            work.run();
        }

        long mainTid = Thread.currentThread().threadId();
        long[] workerTids = (pool != null) ? pool.getWorkerThreadIds() : new long[0];

        long gcCountBefore = totalGcCount();
        long gcTimeBefore = totalGcTimeMs();
        long allocBefore = (SUN_THREAD_MX != null) ? SUN_THREAD_MX.getThreadAllocatedBytes(mainTid) : 0L;
        long mainCpuBefore = THREAD_MX.getThreadCpuTime(mainTid);
        long[] workerCpuBefore = new long[workerTids.length];
        for (int i = 0; i < workerTids.length; i++) {
            workerCpuBefore[i] = workerTids[i] > 0 ? THREAD_MX.getThreadCpuTime(workerTids[i]) : 0L;
        }

        long[] frameNanos = new long[measure];
        long wallStart = System.nanoTime();
        for (int i = 0; i < measure; i++) {
            long f0 = System.nanoTime();
            work.run();
            frameNanos[i] = System.nanoTime() - f0;
        }
        long wallTotal = Math.max(1L, System.nanoTime() - wallStart);

        long mainCpuDelta = Math.max(0L, THREAD_MX.getThreadCpuTime(mainTid) - mainCpuBefore);
        double mainCpuPct = 100.0 * mainCpuDelta / wallTotal;
        double mainCpuMsPerFrame = (mainCpuDelta / 1_000_000.0) / measure;

        double[] workerCpuPct = new double[workerTids.length];
        for (int i = 0; i < workerTids.length; i++) {
            long after = workerTids[i] > 0 ? THREAD_MX.getThreadCpuTime(workerTids[i]) : 0L;
            long delta = Math.max(0L, after - workerCpuBefore[i]);
            workerCpuPct[i] = 100.0 * delta / wallTotal;
        }

        long allocDelta = (SUN_THREAD_MX != null) ? Math.max(0L, SUN_THREAD_MX.getThreadAllocatedBytes(mainTid) - allocBefore) : 0L;
        long gcCount = totalGcCount() - gcCountBefore;
        long gcTime = totalGcTimeMs() - gcTimeBefore;

        Arrays.sort(frameNanos);
        long sum = 0L;
        for (long fn : frameNanos) sum += fn;
        double avgMs = (sum / (double) measure) / 1_000_000.0;
        double p99Ms = frameNanos[Math.min(measure - 1, (int) (measure * 0.99))] / 1_000_000.0;
        double maxMs = frameNanos[measure - 1] / 1_000_000.0;

        return new RunStats(avgMs, p99Ms, maxMs, mainCpuPct, workerCpuPct, mainCpuMsPerFrame,
            allocDelta / measure, gcCount, gcTime);
    }

    private static void printRow(String sizeLabel, String configLabel, RunStats st, double speedup) {
        System.out.printf("  %-12s | %-18s | %8.3f | %8.3f | %8.3f | %6.2fx | %7.1f KB | %s%n",
            sizeLabel, configLabel, st.avgMs, st.p99Ms, st.maxMs, speedup,
            st.allocBytesPerFrame / 1024.0, formatCpu(st));
    }

    private static void printCombinedRow(String scenario, String configLabel, RunStats st, double mainReductionPct, double speedup) {
        double fps = 1000.0 / Math.max(0.001, st.avgMs);
        String redStr = (mainReductionPct == 0.0) ? "   base" : String.format("-%5.1f%%", mainReductionPct);
        System.out.printf("  %-14s | %-16s | %7.2f | %7.2f | %7.0f | %8s | %6.2fx | %s%n",
            scenario, configLabel, st.avgMs, st.p99Ms, fps, redStr, speedup, formatCpu(st));
    }

    private static String formatCpu(RunStats st) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("M:%4.0f%%", st.mainCpuPct));
        if (st.workerCpuPct.length > 0) {
            sb.append(" | W:[");
            for (int i = 0; i < st.workerCpuPct.length; i++) {
                if (i > 0) sb.append(",");
                sb.append(String.format("%3.0f%%", st.workerCpuPct[i]));
            }
            sb.append("]");
        }
        return sb.toString();
    }

    private static long totalGcCount() {
        long c = 0L;
        for (GarbageCollectorMXBean b : GC_BEANS) {
            long x = b.getCollectionCount();
            if (x > 0) c += x;
        }
        return c;
    }

    private static long totalGcTimeMs() {
        long t = 0L;
        for (GarbageCollectorMXBean b : GC_BEANS) {
            long x = b.getCollectionTime();
            if (x > 0) t += x;
        }
        return t;
    }
}
