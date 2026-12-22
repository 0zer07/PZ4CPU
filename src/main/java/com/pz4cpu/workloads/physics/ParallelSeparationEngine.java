package com.pz4cpu.workloads.physics;

import com.pz4cpu.cache.BlockedAdjacencyCache;
import com.pz4cpu.cache.FrameDistanceCache;
import com.pz4cpu.cache.SmartCacheManager;
import com.pz4cpu.config.EngineConfig;
import com.pz4cpu.core.DynamicTaskScheduler;
import com.pz4cpu.core.ThreadSafetyGuard;
import com.pz4cpu.telemetry.PerformanceMonitor;
import zombie.CollisionManager;
import zombie.Lua.Event;
import zombie.Lua.LuaEventManager;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.NetworkZombieAI;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.network.GameServer;
import zombie.vehicles.BaseVehicle;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * Pillar 2A: Snapshot-based Multi-Core Zombie Horde Separation Engine.
 *
 * How it preserves 100% thread safety, gameplay accuracy, and Viewpoint/Lua compatibility:
 * 1. Non-zombie entities (players, animals, pushables, vehicles) bypass deferral and run
 *    vanilla {@code IsoMovingObject.separate()} directly on MainThread (preserving spear charge,
 *    sprint bump, tripping, and PvP rules).
 * 2. Eligible active zombies defer into a compact flat array during {@code MovingObjectUpdateScheduler.update()}.
 * 3. At the end of {@code MovingObjectUpdateScheduler.update()} (strict MainThread barrier before
 *    {@code CollisionManager.ResolveContacts()}):
 *    a) MainThread builds a read-only Structure-of-Arrays (SoA) snapshot AND pre-populates each
 *       unique occupied square's 8-bit {@code blockedMask} via {@link BlockedAdjacencyCache}
 *       strictly on MainThread (100% safe with Viewpoint's {@code Patch_BlockedTo}!).
 *    b) Worker threads evaluate pairwise separation across slices {@code [start, end)}, rejecting
 *       non-overlapping pairs via {@code distSq >= twidth*twidth} (zero sqrt!) and writing ONLY
 *       to per-index output arrays ({@code outDx[i], outDy[i], outSeparated[i]}) plus per-worker
 *       contact/collision queues.
 *    c) MainThread deterministically commits {@code nextX/nextY}, {@code wasSeparated},
 *       {@code CollisionManager.AddContact}, and Lua {@code OnCharacterCollide} callbacks.
 */
public final class ParallelSeparationEngine {

    private static final float PLAYER_RANGE_SQ = 60.0F * 60.0F; // 3600.0f

    private static final class WorkerDeferredEvents {
        final ArrayList<IsoMovingObject> contactA = new ArrayList<>(16);
        final ArrayList<IsoMovingObject> contactB = new ArrayList<>(16);
        final ArrayList<IsoMovingObject> collideA = new ArrayList<>(32);
        final ArrayList<IsoMovingObject> collideB = new ArrayList<>(32);

        void clear() {
            contactA.clear();
            contactB.clear();
            collideA.clear();
            collideB.clear();
        }
    }

    private final EngineConfig config;
    private final DynamicTaskScheduler scheduler;
    private final SmartCacheManager caches;
    private final ThreadSafetyGuard guard;
    private final PerformanceMonitor monitor;

    private boolean collecting = false;

    // Reusable Structure-of-Arrays snapshot buffers (zero per-frame heap allocation)
    private IsoZombie[] zombies = new IsoZombie[512];
    private IsoGridSquare[] squares = new IsoGridSquare[512];
    private float[] snapNextX = new float[512];
    private float[] snapNextY = new float[512];
    private float[] snapZ = new float[512];
    private float[] snapWidth = new float[512];
    private boolean[] snapInRange = new boolean[512];
    private int[] snapBlockedMask = new int[512];

    // Per-index worker outputs (no false sharing across contiguous slices)
    private float[] outDx = new float[512];
    private float[] outDy = new float[512];
    private boolean[] outSeparated = new boolean[512];
    private int count = 0;

    // Per-worker deferred MainThread events (workerIdx 0..maxWorkers)
    private WorkerDeferredEvents[] workerEvents = new WorkerDeferredEvents[33];

    // Cached Lua OnCharacterCollide event handle to skip recording when no Lua mod listens
    private Event onCharCollideEvent;
    private boolean checkedCollideEvent = false;

    public ParallelSeparationEngine(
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
        for (int i = 0; i < workerEvents.length; i++) {
            workerEvents[i] = new WorkerDeferredEvents();
        }
    }

    public boolean isAvailable() {
        return config.isParallelSeparation()
            && guard.isFeatureHealthy(ThreadSafetyGuard.Feature.PARALLEL_SEPARATION);
    }

    public void beginUpdate() {
        count = 0;
        collecting = isAvailable();
    }

    /**
     * Called from {@code @Patch.OnEnter(skipOn = true)} on {@code IsoMovingObject.separate()}.
     * Defers eligible {@link IsoZombie} separation to the multi-core batch pass.
     */
    public boolean tryDeferSeparate(IsoMovingObject obj) {
        if (!collecting || !(obj instanceof IsoZombie zombie)) {
            return false;
        }
        try {
            if (!zombie.isSolidForSeparate() || !zombie.isPushableForSeparate()) {
                return true; // Nothing to do, match vanilla early exit
            }
            if (zombie.getCurrentSquare() == null) {
                return true;
            }
            ensureCapacity(count + 1);
            zombies[count++] = zombie;
            return true;
        } catch (Throwable t) {
            guard.recordFailure(ThreadSafetyGuard.Feature.PARALLEL_SEPARATION, t);
            return false;
        }
    }

    private void ensureCapacity(int needed) {
        if (needed <= zombies.length) return;
        int cap = Math.max(needed, zombies.length * 2);
        zombies = Arrays.copyOf(zombies, cap);
        squares = Arrays.copyOf(squares, cap);
        snapNextX = Arrays.copyOf(snapNextX, cap);
        snapNextY = Arrays.copyOf(snapNextY, cap);
        snapZ = Arrays.copyOf(snapZ, cap);
        snapWidth = Arrays.copyOf(snapWidth, cap);
        snapInRange = Arrays.copyOf(snapInRange, cap);
        snapBlockedMask = Arrays.copyOf(snapBlockedMask, cap);
        outDx = Arrays.copyOf(outDx, cap);
        outDy = Arrays.copyOf(outDy, cap);
        outSeparated = Arrays.copyOf(outSeparated, cap);
    }

    /**
     * Snapshots inputs + cached 8-dir blocked masks on MainThread, fans out pairwise math
     * across worker threads, and commits deltas + Lua/contact callbacks on MainThread.
     */
    public void flushUpdate() {
        collecting = false;
        final int n = count;
        if (n == 0) return;
        count = 0;

        long t0 = System.nanoTime();
        try {
            // Snapshot local player positions once (avoids reading IsoPlayer.players[] inside inner loop)
            final boolean isServer = GameServer.server;
            final int numPlayers = IsoPlayer.numPlayers;
            float p0x = 0, p0y = 0, p1x = 0, p1y = 0, p2x = 0, p2y = 0, p3x = 0, p3y = 0;
            boolean p0 = false, p1 = false, p2 = false, p3 = false;
            if (!isServer) {
                if (numPlayers > 0 && IsoPlayer.players[0] != null) { p0 = true; p0x = IsoPlayer.players[0].getX(); p0y = IsoPlayer.players[0].getY(); }
                if (numPlayers > 1 && IsoPlayer.players[1] != null) { p1 = true; p1x = IsoPlayer.players[1].getX(); p1y = IsoPlayer.players[1].getY(); }
                if (numPlayers > 2 && IsoPlayer.players[2] != null) { p2 = true; p2x = IsoPlayer.players[2].getX(); p2y = IsoPlayer.players[2].getY(); }
                if (numPlayers > 3 && IsoPlayer.players[3] != null) { p3 = true; p3x = IsoPlayer.players[3].getX(); p3y = IsoPlayer.players[3].getY(); }
            }

            final boolean useAdjCache = config.isSmartAdjacencyCache()
                && guard.isFeatureHealthy(ThreadSafetyGuard.Feature.ADJACENCY_CACHE);
            final boolean useDistCache = config.isFrameDistanceCache()
                && guard.isFeatureHealthy(ThreadSafetyGuard.Feature.DISTANCE_CACHE);
            final BlockedAdjacencyCache adjCache = caches.adjacency();
            final FrameDistanceCache distCache = caches.distance();

            // Stage A (MainThread): Build read-only SoA snapshot & resolve blocked masks via cache
            for (int i = 0; i < n; i++) {
                IsoZombie z = zombies[i];
                IsoGridSquare sq = z.getCurrentSquare();
                squares[i] = sq;
                snapNextX[i] = z.getNextX();
                snapNextY[i] = z.getNextY();
                snapZ[i] = z.getZ();
                snapWidth[i] = z.getWidth();
                outDx[i] = 0.0F;
                outDy[i] = 0.0F;
                outSeparated[i] = false;

                if (isServer) {
                    snapInRange[i] = true;
                } else {
                    float minDistSq = -1.0F;
                    if (useDistCache) {
                        minDistSq = distCache.getDistSq(z.getID());
                    }
                    if (minDistSq < 0.0F) {
                        float zx = z.getX();
                        float zy = z.getY();
                        minDistSq = Float.MAX_VALUE;
                        if (p0) { float dx = zx - p0x, dy = zy - p0y; float d = dx * dx + dy * dy; if (d < minDistSq) minDistSq = d; }
                        if (p1) { float dx = zx - p1x, dy = zy - p1y; float d = dx * dx + dy * dy; if (d < minDistSq) minDistSq = d; }
                        if (p2) { float dx = zx - p2x, dy = zy - p2y; float d = dx * dx + dy * dy; if (d < minDistSq) minDistSq = d; }
                        if (p3) { float dx = zx - p3x, dy = zy - p3y; float d = dx * dx + dy * dy; if (d < minDistSq) minDistSq = d; }
                        if (useDistCache) {
                            distCache.putDistSq(z.getID(), minDistSq);
                        }
                    }
                    snapInRange[i] = minDistSq < PLAYER_RANGE_SQ;
                }

                // Compute/lookup 8-direction blocked mask strictly on MainThread (100% Viewpoint safe!)
                int blockedMask = 0;
                if (sq != null) {
                    IsoGridSquare[] surrounding = sq.getSurroundingSquares();
                    long coordKey = useAdjCache ? BlockedAdjacencyCache.packCoord(sq.x, sq.y, sq.z) : 0L;
                    for (int d = 0; d < 8; d++) {
                        IsoGridSquare nb = surrounding[d];
                        if (nb == null || nb.getMovingObjects().isEmpty()) {
                            blockedMask |= (1 << d); // Treat empty/null neighbor as skippable
                            continue;
                        }
                        if (useAdjCache) {
                            int cached = adjCache.lookup(coordKey, d);
                            if (cached == 1) {
                                blockedMask |= (1 << d);
                            } else if (cached == -1) {
                                boolean blk = sq.isBlockedTo(nb);
                                adjCache.store(coordKey, d, blk);
                                if (blk) blockedMask |= (1 << d);
                            }
                        } else {
                            if (sq.isBlockedTo(nb)) {
                                blockedMask |= (1 << d);
                            }
                        }
                    }
                }
                snapBlockedMask[i] = blockedMask;
            }

            // Check whether any Lua listener is attached to OnCharacterCollide
            final boolean recordCollideEvents = hasOnCharacterCollideListeners();
            for (WorkerDeferredEvents we : workerEvents) {
                we.clear();
            }

            // Stage B (Multi-Core Workers): Parallel pairwise separation math
            final IsoZombie[] fZombies = this.zombies;
            final IsoGridSquare[] fSquares = this.squares;
            final float[] fNextX = this.snapNextX;
            final float[] fNextY = this.snapNextY;
            final float[] fZ = this.snapZ;
            final float[] fWidth = this.snapWidth;
            final boolean[] fInRange = this.snapInRange;
            final int[] fBlockedMask = this.snapBlockedMask;
            final float[] fOutDx = this.outDx;
            final float[] fOutDy = this.outDy;
            final boolean[] fOutSep = this.outSeparated;

            scheduler.executeBatch(DynamicTaskScheduler.WorkloadType.SEPARATION, n, (workerIdx, start, end) -> {
                WorkerDeferredEvents events = workerEvents[Math.min(workerIdx, workerEvents.length - 1)];
                for (int i = start; i < end; i++) {
                    IsoGridSquare curSq = fSquares[i];
                    if (curSq == null) continue;

                    IsoZombie self = fZombies[i];
                    float nx = fNextX[i];
                    float ny = fNextY[i];
                    float zz = fZ[i];
                    float w = fWidth[i];
                    boolean inRange = fInRange[i];
                    int mask = fBlockedMask[i];
                    IsoGridSquare[] surrounding = curSq.getSurroundingSquares();

                    float accDx = 0.0F;
                    float accDy = 0.0F;
                    boolean separated = false;
                    boolean abortSelf = false;

                    for (int d = 0; d <= 8 && !abortSelf; d++) {
                        IsoGridSquare sq;
                        if (d == 8) {
                            sq = curSq;
                        } else {
                            if ((mask & (1 << d)) != 0) continue; // Null, empty, or blocked!
                            sq = surrounding[d];
                        }
                        ArrayList<IsoMovingObject> movs = sq.getMovingObjects();
                        int sz = movs.size();
                        for (int m = 0; m < sz; m++) {
                            IsoMovingObject obj = movs.get(m);
                            if (obj == self) continue;
                            if (Math.abs(zz - obj.getZ()) > 0.3F) continue;
                            if (!obj.isSolidForSeparate()) continue;

                            float twidth = w + obj.getWidth();
                            float dx = (nx + accDx) - obj.getNextX();
                            float dy = (ny + accDy) - obj.getNextY();
                            float distSq = dx * dx + dy * dy;

                            // Non-character, non-vehicle object (e.g. pushable) -> contact check matches vanilla
                            if (!(obj instanceof IsoGameCharacter) && !(obj instanceof BaseVehicle)) {
                                if (distSq < twidth * twidth) {
                                    events.contactA.add(self);
                                    events.contactB.add(obj);
                                }
                                abortSelf = true;
                                break;
                            }

                            if (!(obj instanceof IsoGameCharacter)) {
                                continue;
                            }
                            if (distSq >= twidth * twidth) {
                                continue; // Fast reject with ZERO Math.sqrt!
                            }

                            if (inRange) {
                                separated = true;
                                if (self.isPushedByForSeparate(obj)) {
                                    float len = (float) Math.sqrt(distSq);
                                    float pushLen = (len - twidth) * 0.125F; // (len - twidth) / 8.0f
                                    if (len > 1.0E-6F) {
                                        float scale = pushLen / len;
                                        accDx -= dx * scale;
                                        accDy -= dy * scale;
                                    }
                                }
                                if (recordCollideEvents) {
                                    events.collideA.add(self);
                                    events.collideB.add(obj);
                                }
                            }
                        }
                    }

                    fOutDx[i] = accDx;
                    fOutDy[i] = accDy;
                    fOutSep[i] = separated;
                }
            });

            // Stage C (MainThread): Deterministically commit impulses, network flags, contacts, and Lua events
            for (int i = 0; i < n; i++) {
                IsoZombie z = zombies[i];
                if (outDx[i] != 0.0F || outDy[i] != 0.0F) {
                    z.setNextX(z.getNextX() + outDx[i]);
                    z.setNextY(z.getNextY() + outDy[i]);
                }
                if (outSeparated[i]) {
                    NetworkZombieAI ai = z.getNetworkCharacterAI();
                    if (ai != null) {
                        ai.wasSeparated = true;
                    }
                }
                zombies[i] = null;
                squares[i] = null;
            }

            for (WorkerDeferredEvents we : workerEvents) {
                for (int k = 0; k < we.contactA.size(); k++) {
                    CollisionManager.instance.AddContact(we.contactA.get(k), we.contactB.get(k));
                }
                for (int k = 0; k < we.collideA.size(); k++) {
                    we.collideA.get(k).collideWith(we.collideB.get(k));
                }
                we.clear();
            }
        } catch (Throwable t) {
            guard.recordFailure(ThreadSafetyGuard.Feature.PARALLEL_SEPARATION, t);
            Arrays.fill(zombies, 0, n, null);
            Arrays.fill(squares, 0, n, null);
        } finally {
            monitor.recordSeparation(System.nanoTime() - t0, n);
        }
    }

    private boolean hasOnCharacterCollideListeners() {
        if (!checkedCollideEvent) {
            checkedCollideEvent = true;
            try {
                // Reflection-free check via LuaEventManager.AddEvent (returns existing event if present)
                onCharCollideEvent = LuaEventManager.AddEvent("OnCharacterCollide");
            } catch (Throwable ignored) {
                onCharCollideEvent = null;
            }
        }
        return onCharCollideEvent == null || !onCharCollideEvent.callbacks.isEmpty();
    }

    /**
     * Pure standalone parallel horde separation kernel for micro/macro benchmarking on synthetic
     * or captured spatial grids (allows apples-to-apples 1-core vs N-core scaling tests).
     */
    public void runKernelBenchmark(
        int entityCount,
        float[] nextX,
        float[] nextY,
        float[] width,
        int[][] neighborLists,
        float[] outDxBuf,
        float[] outDyBuf
    ) {
        scheduler.executeBatch(DynamicTaskScheduler.WorkloadType.SEPARATION, entityCount, (wIdx, start, end) -> {
            for (int i = start; i < end; i++) {
                float nx = nextX[i];
                float ny = nextY[i];
                float wi = width[i];
                float accDx = 0.0F;
                float accDy = 0.0F;
                int[] nbs = neighborLists[i];
                for (int k = 0; k < nbs.length; k++) {
                    int j = nbs[k];
                    if (j == i) continue;
                    float tw = wi + width[j];
                    float dx = (nx + accDx) - nextX[j];
                    float dy = (ny + accDy) - nextY[j];
                    float distSq = dx * dx + dy * dy;
                    if (distSq < tw * tw && distSq > 1.0E-12F) {
                        float len = (float) Math.sqrt(distSq);
                        float scale = ((len - tw) * 0.125F) / len;
                        accDx -= dx * scale;
                        accDy -= dy * scale;
                    }
                }
                outDxBuf[i] = accDx;
                outDyBuf[i] = accDy;
            }
        });
    }
}
