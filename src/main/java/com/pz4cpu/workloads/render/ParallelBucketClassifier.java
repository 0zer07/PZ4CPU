package com.pz4cpu.workloads.render;

import com.pz4cpu.cache.FrameDistanceCache;
import com.pz4cpu.cache.SmartCacheManager;
import com.pz4cpu.config.EngineConfig;
import com.pz4cpu.core.DynamicTaskScheduler;
import com.pz4cpu.core.ThreadSafetyGuard;
import com.pz4cpu.telemetry.PerformanceMonitor;
import zombie.GameWindow;
import zombie.MovingObjectUpdateScheduler;
import zombie.MovingObjectUpdateSchedulerUpdateBucket;
import zombie.UpdateSchedulerSimulationLevel;
import zombie.characters.IsoPlayer;
import zombie.core.math.PZMath;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoWorld;
import zombie.network.GameServer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.Set;

/**
 * Pillar 3B: Sqrt-Free Parallel Moving-Object Simulation Bucket Classifier.
 *
 * Replaces {@code MovingObjectUpdateScheduler.startFrame()}'s sequential HashSet traversal +
 * per-object {@code DistTo(player)} ({@code Math.sqrt}) with:
 * 1. Flat reusable array snapshot of {@code IsoCell.getObjectList()}.
 * 2. Parallel squared-distance classification ({@code 100, 900, 3600, 6400} thresholds — ZERO sqrt!)
 *    writing pure per-index {@code byte[] bucketOrderIndex} and {@code float[] distSqOut}.
 * 3. Deterministic sequential scatter into the 5 simulation buckets on MainThread + population
 *    of {@link FrameDistanceCache} so {@code ParallelSeparationEngine} reuses the distances for free!
 */
public final class ParallelBucketClassifier {

    private static final float DIST_10_SQ = 100.0F;
    private static final float DIST_30_SQ = 900.0F;
    private static final float DIST_60_SQ = 3600.0F;
    private static final float DIST_80_SQ = 6400.0F;

    private static volatile boolean handlesInit = false;
    private static volatile boolean handlesReady = false;
    private static VarHandle MOS_simulationLevels;
    private static VarHandle MOS_frameCounter;
    // Optional Viewpoint 0.1.7 compatibility bridge: preserves ModelCull.simulationLevel (THIN_UNAWARE)
    private static MethodHandle VP_simulationLevel;
    private static final UpdateSchedulerSimulationLevel[] LEVEL_BY_ORDER;

    static {
        UpdateSchedulerSimulationLevel[] vals = UpdateSchedulerSimulationLevel.values();
        LEVEL_BY_ORDER = new UpdateSchedulerSimulationLevel[vals.length];
        for (UpdateSchedulerSimulationLevel lv : vals) {
            LEVEL_BY_ORDER[lv.getUpdateOrderIndex()] = lv;
        }
    }

    private final EngineConfig config;
    private final DynamicTaskScheduler scheduler;
    private final SmartCacheManager caches;
    private final ThreadSafetyGuard guard;
    private final PerformanceMonitor monitor;

    private IsoMovingObject[] snapObjects = new IsoMovingObject[1024];
    private byte[] outOrderIndex = new byte[1024];
    private float[] outMinDistSq = new float[1024];

    public ParallelBucketClassifier(
        EngineConfig config,
        DynamicTaskScheduler scheduler,
        SmartCacheManager caches,
        ThreadSafetyGuard guard,
        PerformanceMonitor monitor
    ) {
        this.config = config;
        this.scheduler = scheduler;
        this.caches = caches;
        this.guard = guard;
        this.monitor = monitor;
    }

    public static synchronized boolean ensureHandles() {
        if (handlesInit) return handlesReady;
        handlesInit = true;
        try {
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(MovingObjectUpdateScheduler.class, MethodHandles.lookup());
            MOS_simulationLevels = l.findVarHandle(MovingObjectUpdateScheduler.class, "simulationLevels", MovingObjectUpdateSchedulerUpdateBucket[].class);
            MOS_frameCounter = l.findVarHandle(MovingObjectUpdateScheduler.class, "frameCounter", long.class);
            try {
                Class<?> vpHooks = Class.forName("viewpoint.Hooks");
                VP_simulationLevel = MethodHandles.publicLookup().findStatic(
                    vpHooks,
                    "simulationLevel",
                    MethodType.methodType(UpdateSchedulerSimulationLevel.class, IsoMovingObject.class, UpdateSchedulerSimulationLevel.class)
                );
            } catch (Throwable ignored) {
                VP_simulationLevel = null; // Viewpoint not installed
            }
            handlesReady = true;
            return true;
        } catch (Throwable t) {
            System.err.println("[PZ4CPU] ParallelBucketClassifier handle init failed: " + t);
            handlesReady = false;
            return false;
        }
    }

    public boolean isAvailable() {
        return config.isParallelBucketClassification()
            && guard.isFeatureHealthy(ThreadSafetyGuard.Feature.PARALLEL_BUCKETS)
            && ensureHandles();
    }

    /**
     * Drop-in parallel implementation of {@code MovingObjectUpdateScheduler.startFrame()} for client/SP.
     * Server mode falls through cleanly to vanilla ({@code return false}).
     */
    public boolean tryStartFrame(MovingObjectUpdateScheduler mos) {
        if (GameServer.server || !isAvailable()) {
            return false;
        }
        long t0 = System.nanoTime();
        try {
            long fc = (long) MOS_frameCounter.get(mos);
            MOS_frameCounter.set(mos, fc + 1L);

            MovingObjectUpdateSchedulerUpdateBucket[] levels =
                (MovingObjectUpdateSchedulerUpdateBucket[]) MOS_simulationLevels.get(mos);
            for (int i = 0; i < levels.length; i++) {
                levels[i].clear();
            }

            if (IsoWorld.instance == null || IsoWorld.instance.getCell() == null) {
                return true;
            }
            Set<IsoMovingObject> objSet = IsoWorld.instance.getCell().getObjectList();
            int total = objSet.size();
            if (total == 0) {
                return true;
            }

            ensureCapacity(total);
            int n = 0;
            for (IsoMovingObject obj : objSet) {
                if (obj.getCurrentSquare() == null) {
                    obj.setCurrentSquareFromPosition();
                }
                snapObjects[n++] = obj;
            }

            final boolean schedEnabled = mos.isEnabled();
            final float averageFps = GameWindow.averageFPS;
            final int numPlayers = IsoPlayer.numPlayers;
            final IsoPlayer[] players = new IsoPlayer[4];
            final float[] px = new float[4];
            final float[] py = new float[4];
            final int[] pz = new int[4];
            for (int p = 0; p < numPlayers && p < 4; p++) {
                IsoPlayer pl = IsoPlayer.players[p];
                players[p] = pl;
                if (pl != null) {
                    px[p] = pl.getX();
                    py[p] = pl.getY();
                    pz[p] = pl.getZi();
                }
            }

            // Precompute FPS boost steps once outside the entity loop (exact match to vanilla L124-138)
            int fpsBonusSteps = 0;
            if (averageFps > 25.0F) fpsBonusSteps++;
            if (averageFps > 35.0F) fpsBonusSteps++;
            if (averageFps > 45.0F) fpsBonusSteps++;
            if (averageFps > 55.0F) fpsBonusSteps++;
            final int fFpsBonus = fpsBonusSteps;
            final boolean fLowFps20 = averageFps < 20.0F;
            final boolean fLowFps10 = averageFps < 10.0F;

            final IsoMovingObject[] fObjs = this.snapObjects;
            final byte[] fOrder = this.outOrderIndex;
            final float[] fDistSq = this.outMinDistSq;
            final int fullOrd = UpdateSchedulerSimulationLevel.FULL.ordinal();
            final int maxOrd = UpdateSchedulerSimulationLevel.numValues() - 1;

            scheduler.executeBatch(DynamicTaskScheduler.WorkloadType.BUCKET_CLASSIFY, n, (wIdx, start, end) -> {
                for (int i = start; i < end; i++) {
                    IsoMovingObject obj = fObjs[i];
                    if (!schedEnabled) {
                        fOrder[i] = 0; // FULL -> orderIndex 0
                        fDistSq[i] = -1.0F;
                        continue;
                    }
                    UpdateSchedulerSimulationLevel minSim = obj.getMinimumSimulationLevel();
                    if (minSim == UpdateSchedulerSimulationLevel.FULL) {
                        fOrder[i] = 0;
                        fDistSq[i] = -1.0F;
                        continue;
                    }
                    if (!obj.getDoRender() || obj.isSceneCulled()) {
                        fOrder[i] = (byte) minSim.getUpdateOrderIndex();
                        fDistSq[i] = -1.0F;
                        continue;
                    }

                    float minDistSq = Float.MAX_VALUE;
                    int levelSep = Integer.MAX_VALUE;
                    float alpha = 0.0F;
                    float targetAlpha = 0.0F;
                    boolean isPlayerSelf = false;
                    float ox = obj.getX();
                    float oy = obj.getY();
                    int oz = obj.getZi();

                    for (int p = 0; p < numPlayers && p < 4; p++) {
                        IsoPlayer pl = players[p];
                        if (pl != null) {
                            if (pl == obj) {
                                isPlayerSelf = true;
                                break;
                            }
                            float dx = ox - px[p];
                            float dy = oy - py[p];
                            float dSq = dx * dx + dy * dy;
                            if (dSq < minDistSq) minDistSq = dSq;
                            int lSep = Math.abs(oz - pz[p]);
                            if (lSep < levelSep) levelSep = lSep;
                            float a = obj.getAlpha(p);
                            if (a > alpha) alpha = a;
                            float ta = obj.getTargetAlpha(p);
                            if (ta > targetAlpha) targetAlpha = ta;
                        }
                    }

                    if (isPlayerSelf) {
                        fOrder[i] = 0;
                        fDistSq[i] = 0.0F;
                        continue;
                    }

                    fDistSq[i] = minDistSq;

                    int simOrd = fullOrd;
                    int minOrd = minSim.ordinal();

                    if (alpha < 0.25F && targetAlpha < 0.25F) {
                        if (simOrd > 0) simOrd--;
                        if (minDistSq > DIST_10_SQ && simOrd > 0) simOrd--;
                        if (levelSep > 1) simOrd = minOrd;
                    }
                    if (minDistSq > DIST_30_SQ && simOrd > 0) simOrd--;
                    if (minDistSq > DIST_60_SQ) {
                        if (simOrd > 0) simOrd--;
                        if (fLowFps20 && simOrd > 0) simOrd--;
                        if (fLowFps10 && simOrd > 0) simOrd--;
                    }
                    if (minDistSq > DIST_80_SQ) {
                        if (simOrd > 0) simOrd--;
                        if (fLowFps20 && simOrd > 0) simOrd--;
                    }
                    simOrd = Math.min(maxOrd, simOrd + fFpsBonus);
                    if (simOrd < minOrd) simOrd = minOrd;

                    fOrder[i] = (byte) (fullOrd - simOrd);
                }
            });

            // Sequential deterministic scatter into buckets + populate FrameDistanceCache
            final boolean useDistCache = config.isFrameDistanceCache()
                && guard.isFeatureHealthy(ThreadSafetyGuard.Feature.DISTANCE_CACHE);
            final FrameDistanceCache distCache = caches.distance();

            final MethodHandle vpSim = VP_simulationLevel;
            for (int i = 0; i < n; i++) {
                IsoMovingObject obj = snapObjects[i];
                int orderIdx = outOrderIndex[i];
                if (vpSim != null) {
                    UpdateSchedulerSimulationLevel adjusted = (UpdateSchedulerSimulationLevel) vpSim.invokeExact(obj, LEVEL_BY_ORDER[orderIdx]);
                    if (adjusted != null) {
                        orderIdx = adjusted.getUpdateOrderIndex();
                    }
                }
                levels[orderIdx].add(obj);
                if (useDistCache && outMinDistSq[i] >= 0.0F) {
                    distCache.putDistSq(obj.getID(), outMinDistSq[i]);
                }
                snapObjects[i] = null;
            }
            return true;
        } catch (Throwable t) {
            guard.recordFailure(ThreadSafetyGuard.Feature.PARALLEL_BUCKETS, t);
            return false;
        } finally {
            monitor.recordBucketClassify(System.nanoTime() - t0);
        }
    }

    private void ensureCapacity(int needed) {
        if (needed <= snapObjects.length) return;
        int cap = Math.max(needed, snapObjects.length * 2);
        snapObjects = Arrays.copyOf(snapObjects, cap);
        outOrderIndex = Arrays.copyOf(outOrderIndex, cap);
        outMinDistSq = Arrays.copyOf(outMinDistSq, cap);
    }
}
