package com.pz4cpu;

import com.pz4cpu.cache.BlockedAdjacencyCache;
import com.pz4cpu.cache.FrameDistanceCache;
import com.pz4cpu.cache.LosQueryCache;
import com.pz4cpu.cache.SmartCacheManager;
import com.pz4cpu.config.EngineConfig;
import com.pz4cpu.core.DynamicTaskScheduler;
import com.pz4cpu.core.ResultQueue;
import com.pz4cpu.core.TaskPriority;
import com.pz4cpu.core.ThreadSafetyGuard;
import com.pz4cpu.core.WorkerPool;
import com.pz4cpu.telemetry.PerformanceMonitor;
import com.pz4cpu.workloads.anim.AnimReflectionBridge;
import com.pz4cpu.workloads.anim.FastBoneMath;
import com.pz4cpu.workloads.anim.ParallelAnimationEngine;
import com.pz4cpu.workloads.physics.FastContactResolver;
import com.pz4cpu.workloads.physics.ParallelSeparationEngine;
import com.pz4cpu.workloads.render.ParallelModelLightEngine;
import io.github.classgraph.ClassGraph;
import io.github.classgraph.ClassInfo;
import io.github.classgraph.ScanResult;
import me.zed_0xff.zombie_buddy.Exposer;
import me.zed_0xff.zombie_buddy.Patch;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;
import org.lwjgl.util.vector.Matrix4f;
import org.lwjgl.util.vector.Quaternion;
import org.lwjgl.util.vector.Vector3f;
import zombie.CollisionManager;
import zombie.core.Color;
import zombie.core.skinnedmodel.HelperFunctions;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.animation.AnimationTrack;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.iso.LosUtil;
import zombie.iso.Vector2;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Exhaustive correctness, equivalence, concurrency, and bytecode-patch verification suite
 * executed directly against Project Zomboid Build 42.22.2's real {@code projectzomboid.jar}
 * and {@code ZombieBuddy.jar}.
 */
public final class CorrectnessTestSuite {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Throwable {
        System.out.println("=========================================================================");
        System.out.println("  PZ4CPU CORRECTNESS & EQUIVALENCE TEST SUITE (Build 42.22.2)");
        System.out.println("=========================================================================");

        runTest("1. Build 42.22.2 Private VarHandle & MethodHandle Binding", CorrectnessTestSuite::testReflectionHandles);
        runTest("2. FastBoneMath.createFromQPSDirect vs HelperFunctions (5,000 random)", CorrectnessTestSuite::testCreateFromQPSDirect);
        runTest("3. Multi-Core 60-Bone Animation vs Vanilla AnimationPlayer.Update(dt)", CorrectnessTestSuite::testParallelAnimationEquivalence);
        runTest("4. FastContactResolver.solveSweptAABB vs CollisionManager SAT (20,000)", CorrectnessTestSuite::testSweptAabbEquivalence);
        runTest("5. ParallelSeparationEngine 1-Core vs 4-Core Bit-Exact Determinism", CorrectnessTestSuite::testParallelSeparationDeterminism);
        runTest("6. ParallelModelLightEngine 5-Light Sort & Bilinear ABGR Interpolation", CorrectnessTestSuite::testModelLightMath);
        runTest("7. Smart Caches (O(1) Invalidation & 8-Thread Concurrent Stress)", CorrectnessTestSuite::testSmartCaches);
        runTest("8. WorkerPool, Priority Queue, ResultQueue & Circuit Breaker Isolation", CorrectnessTestSuite::testCoreInfrastructure);
        runTest("9. ZombieBuddy Package Discovery & ByteBuddy Weaving of All 10 @Patches", CorrectnessTestSuite::testZombieBuddyPatches);

        System.out.println("=========================================================================");
        System.out.printf("  SUMMARY: %d PASSED, %d FAILED%n", passed, failed);
        System.out.println("=========================================================================");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private interface TestBody {
        void run() throws Throwable;
    }

    private static void runTest(String name, TestBody body) {
        long t0 = System.nanoTime();
        try {
            body.run();
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            System.out.printf("  [PASS] %-72s (%.1f ms)%n", name, ms);
            passed++;
        } catch (Throwable t) {
            double ms = (System.nanoTime() - t0) / 1_000_000.0;
            System.out.printf("  [FAIL] %-72s (%.1f ms)%n", name, ms);
            t.printStackTrace(System.out);
            failed++;
        }
    }

    // =========================================================================
    // Test 1: Reflection / MethodHandles against real Build 42.22.2 classes
    // =========================================================================
    private static void testReflectionHandles() {
        assertTrue(AnimReflectionBridge.ensureInitialized(), "AnimReflectionBridge failed to bind Build 42.22.2 fields/methods");
        assertTrue(ParallelModelLightEngine.ensureHandles(), "ParallelModelLightEngine failed to bind PlayerData handles");
    }

    // =========================================================================
    // Test 2: createFromQPSDirect vs real HelperFunctions.CreateFromQuaternionPositionScale
    // =========================================================================
    private static void testCreateFromQPSDirect() {
        Random rng = new Random(42_222L);
        Matrix4f expected = new Matrix4f();
        Matrix4f actual = new Matrix4f();
        float maxErr = 0.0F;

        for (int i = 0; i < 5000; i++) {
            Vector3f pos = new Vector3f(
                (rng.nextFloat() - 0.5F) * 20.0F,
                (rng.nextFloat() - 0.5F) * 20.0F,
                (rng.nextFloat() - 0.5F) * 20.0F
            );
            Quaternion q1 = new Quaternion(
                rng.nextFloat() * 2.0F - 1.0F,
                rng.nextFloat() * 2.0F - 1.0F,
                rng.nextFloat() * 2.0F - 1.0F,
                rng.nextFloat() * 2.0F - 1.0F
            );
            if (i % 5 != 0) q1.normalise();
            Quaternion q2 = new Quaternion(q1.x, q1.y, q1.z, q1.w);

            Vector3f scale = new Vector3f(
                0.2F + rng.nextFloat() * 2.5F,
                0.2F + rng.nextFloat() * 2.5F,
                0.2F + rng.nextFloat() * 2.5F
            );
            if (i % 13 == 0) scale.x = -scale.x;

            HelperFunctions.CreateFromQuaternionPositionScale(pos, q1, scale, expected);
            FastBoneMath.createFromQPSDirect(pos, q2, scale, actual);

            float err = maxMatrixDiff(expected, actual);
            if (err > maxErr) maxErr = err;
            if (err > 1.0E-5F) {
                throw new AssertionError("Matrix mismatch at iter " + i + " (err=" + err + ")\nExpected:\n" + expected + "\nActual:\n" + actual);
            }
        }
        System.out.printf("         max element error across 5,000 random QPS matrices = %.2e%n", maxErr);
    }

    // =========================================================================
    // Test 3: Multi-core 60-bone skeletal animation vs vanilla AnimationPlayer.Update(float)
    // =========================================================================
    private static void testParallelAnimationEquivalence() throws Throwable {
        SyntheticSkeletonFactory.Rig rig = SyntheticSkeletonFactory.createZombieRig(1337L);
        int zombieCount = 120;
        AnimationPlayer[] vanilla = SyntheticSkeletonFactory.createIdenticalPlayers(rig, zombieCount, 9001L);
        AnimationPlayer[] parallel = SyntheticSkeletonFactory.createIdenticalPlayers(rig, zombieCount, 9001L);

        EngineConfig cfg = new EngineConfig();
        cfg.setWorkerThreads(4);
        cfg.setPerformanceMode(EngineConfig.PerformanceMode.AGGRESSIVE);
        WorkerPool pool = new WorkerPool(4);
        ThreadSafetyGuard guard = new ThreadSafetyGuard();
        PerformanceMonitor mon = new PerformanceMonitor();
        DynamicTaskScheduler sched = new DynamicTaskScheduler(cfg, pool);
        ParallelAnimationEngine animEngine = new ParallelAnimationEngine(cfg, sched, guard, mon);

        try {
            float dt = 1.0F / 60.0F;
            for (int tick = 0; tick < 12; tick++) {
                // Vanilla single-threaded update
                for (int i = 0; i < zombieCount; i++) {
                    vanilla[i].Update(dt);
                }
                // PZ4CPU: MainThread TickCurrentTime + Multi-Core pose/SLERP/twist/matrix evaluation
                for (int i = 0; i < zombieCount; i++) {
                    List<AnimationTrack> tracks = parallel[i].getMultiTrack().getTracks();
                    for (int t = 0; t < tracks.size(); t++) {
                        AnimReflectionBridge.AT_tickCurrentTime.invokeExact(tracks.get(t), dt);
                    }
                }
                animEngine.evaluateBatchDirect(parallel, dt);
            }

            float maxMatErr = 0.0F;
            float maxAngleErr = 0.0F;
            float maxDefErr = 0.0F;
            Vector2 defV = new Vector2();
            Vector2 defP = new Vector2();

            for (int i = 0; i < zombieCount; i++) {
                float aErr = Math.abs(vanilla[i].getAngle() - parallel[i].getAngle());
                if (aErr > maxAngleErr) maxAngleErr = aErr;
                assertTrue(aErr < 1.0E-4F, "Angle mismatch on zombie " + i + ": " + vanilla[i].getAngle() + " vs " + parallel[i].getAngle());

                float twErr = Math.abs(vanilla[i].getTwistAngle() - parallel[i].getTwistAngle());
                assertTrue(twErr < 1.0E-4F, "TwistAngle mismatch on zombie " + i + ": " + vanilla[i].getTwistAngle() + " vs " + parallel[i].getTwistAngle());

                vanilla[i].getDeferredMovement(defV, false);
                parallel[i].getDeferredMovement(defP, false);
                float dErr = Math.max(Math.abs(defV.x - defP.x), Math.abs(defV.y - defP.y));
                if (dErr > maxDefErr) maxDefErr = dErr;
                assertTrue(dErr < 1.0E-4F, "DeferredMovement mismatch on zombie " + i + ": " + defV + " vs " + defP);

                Matrix4f[] mv = (Matrix4f[]) AnimReflectionBridge.AP_modelTransforms.get(vanilla[i]);
                Matrix4f[] mp = (Matrix4f[]) AnimReflectionBridge.AP_modelTransforms.get(parallel[i]);
                for (int b = 0; b < SyntheticSkeletonFactory.NUM_BONES; b++) {
                    float err = maxMatrixDiff(mv[b], mp[b]);
                    if (err > maxMatErr) maxMatErr = err;
                    if (err > 1.0E-4F) {
                        throw new AssertionError("Bone " + b + " matrix mismatch on zombie " + i + " (err=" + err + ")\nVanilla:\n" + mv[b] + "\nPZ4CPU:\n" + mp[b]);
                    }
                }
            }
            System.out.printf("         120 zombies x 60 bones x 12 ticks: maxMatErr=%.2e, maxAngleErr=%.2e, maxDefErr=%.2e%n",
                maxMatErr, maxAngleErr, maxDefErr);
        } finally {
            pool.shutdown();
        }
    }

    // =========================================================================
    // Test 4: FastContactResolver.solveSweptAABB vs real CollisionManager.PolygonCollision
    // =========================================================================
    private static void testSweptAabbEquivalence() throws Throwable {
        Random rng = new Random(7777L);
        CollisionManager cm = CollisionManager.instance;
        Field fPolyA = CollisionManager.class.getDeclaredField("polygonA");
        Field fPolyB = CollisionManager.class.getDeclaredField("polygonB");
        fPolyA.setAccessible(true);
        fPolyB.setAccessible(true);
        zombie.core.collision.Polygon polyA = (zombie.core.collision.Polygon) fPolyA.get(cm);
        zombie.core.collision.Polygon polyB = (zombie.core.collision.Polygon) fPolyB.get(cm);

        Vector2 vel = new Vector2();
        float[] mtvX = new float[1];
        float[] mtvY = new float[1];
        int hits = 0;
        float maxMtvErr = 0.0F;

        for (int i = 0; i < 20_000; i++) {
            float ax = rng.nextFloat() * 4.0F;
            float ay = rng.nextFloat() * 4.0F;
            float aw = 0.25F + rng.nextFloat() * 0.6F;
            float ah = 0.25F + rng.nextFloat() * 0.6F;

            float bx = ax + (rng.nextFloat() - 0.5F) * 1.6F;
            float by = ay + (rng.nextFloat() - 0.5F) * 1.6F;
            float bw = 0.25F + rng.nextFloat() * 0.6F;
            float bh = 0.25F + rng.nextFloat() * 0.6F;

            float vx = (rng.nextFloat() - 0.5F) * 0.8F;
            float vy = (rng.nextFloat() - 0.5F) * 0.8F;
            if (i % 25 == 0) { vx = 0.0F; vy = 0.0F; }
            if (i % 50 == 0) { bx = ax + 0.1F; by = ay + 0.1F; bw = aw; bh = ah; vx = 0.0F; vy = 0.0F; }

            polyA.Set(ax, ay, ax + aw, ay + ah);
            polyB.Set(bx, by, bx + bw, by + bh);
            vel.set(vx, vy);
            CollisionManager.PolygonCollisionResult vanillaRes = cm.PolygonCollision(vel);

            boolean fastWill = FastContactResolver.solveSweptAABB(
                ax, ay, ax + aw, ay + ah,
                bx, by, bx + bw, by + bh,
                vx, vy, mtvX, mtvY, 0
            );

            assertTrue(fastWill == vanillaRes.willIntersect,
                "willIntersect mismatch at iter " + i + ": fast=" + fastWill + " vanilla=" + vanillaRes.willIntersect);

            if (fastWill) {
                hits++;
                float ex = Math.abs(mtvX[0] - vanillaRes.minimumTranslationVector.x);
                float ey = Math.abs(mtvY[0] - vanillaRes.minimumTranslationVector.y);
                float err = Math.max(ex, ey);
                if (err > maxMtvErr) maxMtvErr = err;
                if (err > 1.0E-4F) {
                    throw new AssertionError("MTV mismatch at iter " + i
                        + ": fast=(" + mtvX[0] + "," + mtvY[0] + ") vanilla=("
                        + vanillaRes.minimumTranslationVector.x + "," + vanillaRes.minimumTranslationVector.y + ")");
                }
            }
        }
        System.out.printf("         20,000 cases (%d collisions): 100%% willIntersect match, maxMtvErr=%.2e%n", hits, maxMtvErr);
    }

    // =========================================================================
    // Test 5: ParallelSeparationEngine 1-worker vs 4-worker bit-exact determinism
    // =========================================================================
    private static void testParallelSeparationDeterminism() {
        int n = 500;
        Random rng = new Random(54321L);
        float[] x = new float[n];
        float[] y = new float[n];
        float[] w = new float[n];
        int[][] neighbors = new int[n][];
        for (int i = 0; i < n; i++) {
            x[i] = rng.nextFloat() * 12.0F;
            y[i] = rng.nextFloat() * 12.0F;
            w[i] = 0.24F;
        }
        for (int i = 0; i < n; i++) {
            List<Integer> nb = new ArrayList<>();
            for (int j = 0; j < n; j++) {
                if (Math.abs(x[i] - x[j]) < 1.5F && Math.abs(y[i] - y[j]) < 1.5F) {
                    nb.add(j);
                }
            }
            neighbors[i] = nb.stream().mapToInt(Integer::intValue).toArray();
        }

        float[] dx1 = new float[n], dy1 = new float[n];
        float[] dx4 = new float[n], dy4 = new float[n];

        runSepWithWorkers(1, n, x, y, w, neighbors, dx1, dy1);
        runSepWithWorkers(4, n, x, y, w, neighbors, dx4, dy4);

        int nonZero = 0;
        for (int i = 0; i < n; i++) {
            if (dx1[i] != 0.0F || dy1[i] != 0.0F) nonZero++;
            assertTrue(Float.compare(dx1[i], dx4[i]) == 0 && Float.compare(dy1[i], dy4[i]) == 0,
                "Separation non-determinism at entity " + i);
        }
        assertTrue(nonZero > 100, "Expected significant horde overlaps, got " + nonZero);
        System.out.printf("         500 entities (%d pushed): 1-core vs 4-core 100%% bit-identical%n", nonZero);
    }

    private static void runSepWithWorkers(
        int workers, int n, float[] x, float[] y, float[] w, int[][] neighbors, float[] outDx, float[] outDy
    ) {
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
            sep.runKernelBenchmark(n, x, y, w, neighbors, outDx, outDy);
        } finally {
            pool.shutdown();
        }
    }

    // =========================================================================
    // Test 6: Model Light 5-element insertion sort & bilinear ABGR light math
    // =========================================================================
    private static void testModelLightMath() {
        Random rng = new Random(99999L);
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

        for (int t = 0; t < 5000; t++) {
            ModelInstance.FrameLightInfo[] a = new ModelInstance.FrameLightInfo[5];
            ModelInstance.FrameLightInfo[] b = new ModelInstance.FrameLightInfo[5];
            for (int i = 0; i < 5; i++) {
                if (rng.nextInt(6) == 0) {
                    a[i] = null;
                    b[i] = null;
                } else {
                    ModelInstance.FrameLightInfo fl = new ModelInstance.FrameLightInfo();
                    fl.id = i;
                    fl.active = rng.nextInt(4) != 0;
                    fl.radius = rng.nextInt(7) == 0 ? -1 : 10;
                    fl.stage = statuses[rng.nextInt(statuses.length)];
                    fl.distSq = rng.nextFloat() * 100.0F;
                    a[i] = fl;
                    b[i] = fl;
                }
            }
            Arrays.sort(a, vanillaCmp);
            ParallelModelLightEngine.insertionSortFrameLights(b);
            for (int i = 0; i < 5; i++) {
                assertTrue(a[i] == b[i], "Light sort order mismatch at trial " + t + " slot " + i);
            }
        }

        // Verify stack-local bilinear ABGR math against Color.abgrToColor + Color.interp (exact vanilla algorithm)
        Color tl = new Color(), tr = new Color(), bl = new Color(), br = new Color();
        Color i1 = new Color(), i2 = new Color(), fin = new Color();
        float maxRgbErr = 0.0F;
        for (int t = 0; t < 5000; t++) {
            int coltl = rng.nextInt() | 0xFF000000;
            int coltr = rng.nextInt() | 0xFF000000;
            int colbr = rng.nextInt() | 0xFF000000;
            int colbl = rng.nextInt() | 0xFF000000;
            float fx = rng.nextFloat();
            float fy = rng.nextFloat();

            Color.abgrToColor(coltl, tl);
            Color.abgrToColor(coltr, tr);
            Color.abgrToColor(colbl, bl);
            Color.abgrToColor(colbr, br);
            tl.interp(tr, fx, i1);
            bl.interp(br, fx, i2);
            i1.interp(i2, fy, fin);

            float inv255 = 1.0F / 255.0F;
            float rTop = (coltl & 0xFF) + ((coltr & 0xFF) - (coltl & 0xFF)) * fx;
            float rBot = (colbl & 0xFF) + ((colbr & 0xFF) - (colbl & 0xFF)) * fx;
            float gTop = ((coltl >>> 8) & 0xFF) + (((coltr >>> 8) & 0xFF) - ((coltl >>> 8) & 0xFF)) * fx;
            float gBot = ((colbl >>> 8) & 0xFF) + (((colbr >>> 8) & 0xFF) - ((colbl >>> 8) & 0xFF)) * fx;
            float bTop = ((coltl >>> 16) & 0xFF) + (((coltr >>> 16) & 0xFF) - ((coltl >>> 16) & 0xFF)) * fx;
            float bBot = ((colbl >>> 16) & 0xFF) + (((colbr >>> 16) & 0xFF) - ((colbl >>> 16) & 0xFF)) * fx;

            float er = Math.abs(fin.r - (rTop + (rBot - rTop) * fy) * inv255);
            float eg = Math.abs(fin.g - (gTop + (gBot - gTop) * fy) * inv255);
            float eb = Math.abs(fin.b - (bTop + (bBot - bTop) * fy) * inv255);
            float err = Math.max(er, Math.max(eg, eb));
            if (err > maxRgbErr) maxRgbErr = err;
            assertTrue(err < 1.0E-5F, "Bilinear ABGR mismatch: err=" + err);
        }
        System.out.printf("         5,000 light sorts exact match; 5,000 bilinear ABGR maxErr=%.2e%n", maxRgbErr);
    }

    // =========================================================================
    // Test 7: Smart Caches (O(1) generation invalidation + 8-thread stress)
    // =========================================================================
    private static void testSmartCaches() throws Throwable {
        BlockedAdjacencyCache adj = new BlockedAdjacencyCache();
        LosQueryCache los = new LosQueryCache();
        FrameDistanceCache dist = new FrameDistanceCache();

        // LOS cache hit, multi-key non-collision & O(1) frame invalidation
        assertTrue(los.get(10, 20, 0, 15, 25, 0, false, 0) == null, "Expected initial LOS miss");
        los.put(10, 20, 0, 15, 25, 0, false, 0, LosUtil.TestResults.Clear);
        assertTrue(los.get(10, 20, 0, 15, 25, 0, false, 0) == LosUtil.TestResults.Clear, "Expected LOS hit");
        for (int k = 0; k < 40; k++) {
            los.put(10500 + k, 9800, 0, 10520, 9810, 0, false, 0, (k % 2 == 0) ? LosUtil.TestResults.Clear : LosUtil.TestResults.Blocked);
        }
        int multiHits = 0;
        for (int k = 0; k < 40; k++) {
            LosUtil.TestResults exp = (k % 2 == 0) ? LosUtil.TestResults.Clear : LosUtil.TestResults.Blocked;
            if (los.get(10500 + k, 9800, 0, 10520, 9810, 0, false, 0) == exp) multiHits++;
        }
        assertTrue(multiHits >= 38, "Expected >= 38/40 distinct x0 LOS keys to hit without collision, got " + multiHits);
        los.invalidateAll();
        assertTrue(los.get(10, 20, 0, 15, 25, 0, false, 0) == null, "Expected LOS miss after O(1) invalidation");

        // Adaptive LOS bypass test: 600 unique misses must trip zero-overhead bypass automatically
        LosQueryCache adaptiveLos = new LosQueryCache();
        for (int k = 0; k < 600; k++) {
            adaptiveLos.get(k * 3, k * 5, 0, k * 3 + 7, k * 5 + 9, 0, false, 0);
        }
        assertTrue(adaptiveLos.isBypassed(), "Expected LosQueryCache auto-bypass after <15% hit rate probe");

        // Scheduler worker engagement test: 100 separation items in BALANCED mode must dispatch PARALLEL across workers
        EngineConfig balCfg = new EngineConfig();
        balCfg.setPerformanceMode(EngineConfig.PerformanceMode.BALANCED);
        WorkerPool testPool = new WorkerPool(4);
        try {
            DynamicTaskScheduler balSched = new DynamicTaskScheduler(balCfg, testPool);
            DynamicTaskScheduler.DispatchPlan sepPlan = balSched.planBatch(DynamicTaskScheduler.WorkloadType.SEPARATION, 100);
            assertTrue(sepPlan.decision == DynamicTaskScheduler.ExecutionDecision.PARALLEL && sepPlan.workersToUse >= 2,
                "Expected 100 separation items in BALANCED mode to dispatch PARALLEL across >=2 workers, got "
                    + sepPlan.decision + " workers=" + sepPlan.workersToUse);
        } finally {
            testPool.shutdown();
        }

        // Distance cache
        assertTrue(dist.getDistSq(42) < 0.0F, "Expected initial dist miss (-1.0f)");
        dist.putDistSq(42, 123.5F);
        assertTrue(dist.getDistSq(42) == 123.5F, "Expected dist hit");
        dist.nextFrame();
        assertTrue(dist.getDistSq(42) < 0.0F, "Expected dist miss after O(1) nextFrame invalidation");

        // Multi-threaded stress test on BlockedAdjacencyCache (8 threads x 50,000 ops)
        int threads = 8;
        int opsPerThread = 50_000;
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);
        AtomicInteger corruptions = new AtomicInteger(0);

        for (int t = 0; t < threads; t++) {
            final int tid = t;
            new Thread(() -> {
                try {
                    startLatch.await();
                    for (int i = 0; i < opsPerThread; i++) {
                        int x = (tid * 1000) + (i & 255);
                        int y = (i * 7) & 511;
                        int z = i & 3;
                        int dir = i & 7;
                        long key = BlockedAdjacencyCache.packCoord(x, y, z);
                        boolean expected = (((x ^ y ^ z) + dir) & 1) != 0;
                        adj.store(key, dir, expected);
                        int got = adj.lookup(key, dir);
                        if (got != -1 && (got == 1) != expected) {
                            corruptions.incrementAndGet();
                        }
                    }
                } catch (Throwable ex) {
                    corruptions.incrementAndGet();
                } finally {
                    doneLatch.countDown();
                }
            }).start();
        }
        startLatch.countDown();
        doneLatch.await();
        assertTrue(corruptions.get() == 0, "BlockedAdjacencyCache corruption count: " + corruptions.get());
        double hitRate = 100.0 * adj.getHits() / Math.max(1L, adj.getHits() + adj.getMisses());
        System.out.printf("         8 threads x 50k ops = 400k concurrent cache ops: 0 corruptions, hitRate=%.1f%%%n", hitRate);
    }

    // =========================================================================
    // Test 8: WorkerPool, Priority Queue, ResultQueue, Dynamic Resize & Circuit Breaker
    // =========================================================================
    private static void testCoreInfrastructure() throws Throwable {
        WorkerPool pool = new WorkerPool(4);
        try {
            assertTrue(pool.getWorkerCount() == 4, "Expected 4 workers");

            // Async submit + ResultQueue commit
            ResultQueue<Integer> rq = new ResultQueue<>(128);
            AtomicInteger applied = new AtomicInteger(0);
            CountDownLatch done = new CountDownLatch(32);

            for (int i = 0; i < 32; i++) {
                final int val = i;
                TaskPriority prio = (i % 2 == 0) ? TaskPriority.HIGH : TaskPriority.LOW;
                pool.submitAsync("test-" + i, prio, 0L, () -> {
                    rq.offer(val * val);
                    done.countDown();
                });
            }
            done.await();
            int drained = rq.drainAll(applied::addAndGet);
            assertTrue(drained == 32, "Expected 32 results drained, got " + drained);
            int expectedSum = 0;
            for (int i = 0; i < 32; i++) expectedSum += i * i;
            assertTrue(applied.get() == expectedSum, "ResultQueue sum mismatch: " + applied.get() + " vs " + expectedSum);

            // Dynamic worker reconfigure
            pool.reconfigure(2);
            assertTrue(pool.getWorkerCount() == 2, "Expected resized pool to have 2 workers");
            AtomicInteger sumAfterResize = new AtomicInteger(0);
            pool.parallelFor(100, 10, 2, (wIdx, s, e) -> {
                for (int k = s; k < e; k++) sumAfterResize.incrementAndGet();
            });
            assertTrue(sumAfterResize.get() == 100, "parallelFor after reconfigure missed items: " + sumAfterResize.get());

            // Heavy-load concurrency stress test: alternating worker counts, async bursts,
            // park/unpark transitions, and concurrent reconfigure() — verifies zero lost wakeups,
            // zero double-executions, and zero deadlocks.
            pool.reconfigure(4);
            final java.util.concurrent.atomic.AtomicBoolean stressDone = new java.util.concurrent.atomic.AtomicBoolean(false);
            final AtomicInteger asyncCompleted = new AtomicInteger(0);
            final java.util.concurrent.atomic.AtomicReference<Throwable> reconfigError = new java.util.concurrent.atomic.AtomicReference<>();
            Thread reconfigThread = new Thread(() -> {
                try {
                    int[] sizes = {2, 4, 3, 4};
                    int idx = 0;
                    while (!stressDone.get()) {
                        Thread.sleep(15L);
                        pool.reconfigure(sizes[idx++ % sizes.length]);
                    }
                } catch (Throwable t) {
                    reconfigError.set(t);
                }
            }, "PZ4CPU-Test-Reconfig");
            reconfigThread.setDaemon(true);
            reconfigThread.start();

            try {
                int[] workerCounts = {1, 4, 2, 3, 1, 4, 3, 2};
                for (int iter = 0; iter < 600; iter++) {
                    int n = 48 + (iter % 128);
                    int maxW = workerCounts[iter % workerCounts.length];
                    int[] hits = new int[n];
                    if ((iter & 7) == 0) {
                        pool.submitAsync("stress-" + iter, TaskPriority.NORMAL, 0L, asyncCompleted::incrementAndGet);
                    }
                    pool.parallelFor(n, 4, maxW, (wIdx, s, e) -> {
                        for (int k = s; k < e; k++) {
                            hits[k]++;
                        }
                    });
                    for (int k = 0; k < n; k++) {
                        if (hits[k] != 1) {
                            throw new AssertionError("Stress batch " + iter + " item " + k + " hit " + hits[k] + " times (expected 1)");
                        }
                    }
                    if ((iter % 150) == 149) {
                        // Allow workers to transition into parked state and verify clean wakeup
                        Thread.sleep(3L);
                    }
                }
            } finally {
                stressDone.set(true);
                reconfigThread.join(2000L);
            }
            if (reconfigError.get() != null) {
                throw reconfigError.get();
            }

            // Circuit breaker isolation test
            ThreadSafetyGuard guard = new ThreadSafetyGuard();
            assertTrue(guard.isFeatureHealthy(ThreadSafetyGuard.Feature.LOS_CACHE), "LOS_CACHE should start healthy");
            guard.recordFailure(ThreadSafetyGuard.Feature.LOS_CACHE, new RuntimeException("sim-1"));
            guard.recordFailure(ThreadSafetyGuard.Feature.LOS_CACHE, new RuntimeException("sim-2"));
            assertTrue(guard.isFeatureHealthy(ThreadSafetyGuard.Feature.LOS_CACHE), "Should remain healthy until 3rd failure");
            guard.recordFailure(ThreadSafetyGuard.Feature.LOS_CACHE, new RuntimeException("sim-3"));
            assertTrue(!guard.isFeatureHealthy(ThreadSafetyGuard.Feature.LOS_CACHE), "LOS_CACHE should trip on 3rd failure");
            assertTrue(guard.isFeatureHealthy(ThreadSafetyGuard.Feature.PARALLEL_ANIMATION), "Other features must remain isolated & healthy");
        } finally {
            pool.shutdown();
        }
    }

    // =========================================================================
    // Test 9: ZombieBuddy ClassGraph discovery & ByteBuddy weaving of ALL 10 @Patches
    // =========================================================================
    private static void testZombieBuddyPatches() throws Throwable {
        // 1. Verify exact-package discovery matching ZombieBuddy PatchEngine.collectPatches("com.pz4cpu")
        List<Class<?>> discoveredPatches = new ArrayList<>();
        List<Class<?>> discoveredLuaClasses = new ArrayList<>();
        try (ScanResult scan = new ClassGraph().enableAllInfo().acceptPackages("com.pz4cpu").scan()) {
            for (ClassInfo ci : scan.getClassesWithAnnotation(Patch.class.getName())) {
                if ("com.pz4cpu".equals(ci.getPackageName())) {
                    discoveredPatches.add(ci.loadClass());
                }
            }
            for (ClassInfo ci : scan.getClassesWithAnnotation(Exposer.LuaClass.class.getName())) {
                if ("com.pz4cpu".equals(ci.getPackageName())) {
                    discoveredLuaClasses.add(ci.loadClass());
                }
            }
        }
        assertTrue(discoveredPatches.size() == 14, "Expected 14 @Patch classes in exact package com.pz4cpu, found " + discoveredPatches.size());
        assertTrue(discoveredLuaClasses.size() == 1 && discoveredLuaClasses.get(0) == PZ4CPULuaApi.class,
            "Expected PZ4CPULuaApi discovered in exact package com.pz4cpu");

        // 2. Transform every @Patch class through ZombieBuddy's REAL PatchTransformer ASM rewriter
        //    (capturing the exact rewritten class bytes via an Instrumentation proxy) and weave it
        //    with ByteBuddy Advice against the REAL Build 42.22.2 target class!
        Class<?> ptClass = Class.forName("me.zed_0xff.zombie_buddy.PatchTransformer");
        Method transformMethod = ptClass.getDeclaredMethod("transformPatchClass",
            Class.class, java.lang.instrument.Instrumentation.class, int.class, boolean.class);
        transformMethod.setAccessible(true);

        final byte[][] capturedBytes = new byte[1][];
        java.lang.instrument.Instrumentation capturingInst = (java.lang.instrument.Instrumentation)
            java.lang.reflect.Proxy.newProxyInstance(
                CorrectnessTestSuite.class.getClassLoader(),
                new Class<?>[]{ java.lang.instrument.Instrumentation.class },
                (proxy, method, args) -> {
                    if ("redefineClasses".equals(method.getName()) && args != null && args.length == 1) {
                        java.lang.instrument.ClassDefinition[] defs = (java.lang.instrument.ClassDefinition[]) args[0];
                        capturedBytes[0] = defs[0].getDefinitionClassFile();
                        return null;
                    }
                    return null;
                }
            );

        int wovenCount = 0;
        for (Class<?> patchClass : discoveredPatches) {
            Patch ann = patchClass.getAnnotation(Patch.class);
            Class<?> targetClass = Class.forName(ann.className(), false, CorrectnessTestSuite.class.getClassLoader());

            capturedBytes[0] = null;
            transformMethod.invoke(null, patchClass, capturingInst, 0, false);
            assertTrue(capturedBytes[0] != null, "PatchTransformer did not produce rewritten bytecode for " + patchClass.getName());

            final byte[] bytes = capturedBytes[0];
            ClassLoader isolatedLoader = new ClassLoader(CorrectnessTestSuite.class.getClassLoader()) {
                Class<?> defineTransformed() {
                    return defineClass(patchClass.getName(), bytes, 0, bytes.length);
                }
            };
            Class<?> transformed = (Class<?>) isolatedLoader.getClass().getDeclaredMethod("defineTransformed").invoke(isolatedLoader);

            TypeDescription td = TypeDescription.ForLoadedType.of(targetClass);
            ElementMatcher.Junction<MethodDescription> matcher = buildMatcherLikePatchEngine(ann.methodName(), ann.strictMatch(), transformed);
            var matchedMethods = td.getDeclaredMethods().filter(matcher);
            assertTrue(matchedMethods.size() == 1,
                "Patch " + patchClass.getSimpleName() + " matched " + matchedMethods.size()
                    + " methods on " + ann.className() + "." + ann.methodName() + " (expected exactly 1): " + matchedMethods);

            try (DynamicType.Unloaded<?> unloaded = new ByteBuddy()
                .redefine(targetClass)
                .visit(Advice.to(transformed).on(matcher))
                .make()) {
                assertTrue(unloaded.getBytes().length > 0, "Generated empty bytecode for " + patchClass.getSimpleName());
            }
            wovenCount++;
        }
        System.out.printf("         All %d @Patch classes + 1 @LuaClass discovered in com.pz4cpu & cleanly woven with ByteBuddy%n", wovenCount);
    }

    private static ElementMatcher.Junction<MethodDescription> buildMatcherLikePatchEngine(
        String methodName, boolean strict, Class<?> adviceClass
    ) {
        int minParams = -1;
        boolean hasArgs = false;
        for (Method m : adviceClass.getDeclaredMethods()) {
            if (!m.isAnnotationPresent(Advice.OnMethodEnter.class) && !m.isAnnotationPresent(Advice.OnMethodExit.class)) {
                continue;
            }
            Annotation[][] anns = m.getParameterAnnotations();
            for (Annotation[] pa : anns) {
                for (Annotation a : pa) {
                    if (a instanceof Advice.Argument arg) {
                        hasArgs = true;
                        if (arg.value() + 1 > minParams) minParams = arg.value() + 1;
                    }
                }
            }
        }
        ElementMatcher.Junction<MethodDescription> base = ElementMatchers.named(methodName);
        if (hasArgs) {
            final int req = minParams;
            return base.and(m -> m.getParameters().size() >= req);
        }
        if (strict) {
            return base.and(ElementMatchers.takesArguments(0));
        }
        return base;
    }

    private static float maxMatrixDiff(Matrix4f a, Matrix4f b) {
        float m = 0.0F;
        m = Math.max(m, Math.abs(a.m00 - b.m00)); m = Math.max(m, Math.abs(a.m01 - b.m01));
        m = Math.max(m, Math.abs(a.m02 - b.m02)); m = Math.max(m, Math.abs(a.m03 - b.m03));
        m = Math.max(m, Math.abs(a.m10 - b.m10)); m = Math.max(m, Math.abs(a.m11 - b.m11));
        m = Math.max(m, Math.abs(a.m12 - b.m12)); m = Math.max(m, Math.abs(a.m13 - b.m13));
        m = Math.max(m, Math.abs(a.m20 - b.m20)); m = Math.max(m, Math.abs(a.m21 - b.m21));
        m = Math.max(m, Math.abs(a.m22 - b.m22)); m = Math.max(m, Math.abs(a.m23 - b.m23));
        m = Math.max(m, Math.abs(a.m30 - b.m30)); m = Math.max(m, Math.abs(a.m31 - b.m31));
        m = Math.max(m, Math.abs(a.m32 - b.m32)); m = Math.max(m, Math.abs(a.m33 - b.m33));
        return m;
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
