package com.pz4cpu.workloads.world;

import com.pz4cpu.cache.SmartCacheManager;
import com.pz4cpu.config.EngineConfig;
import com.pz4cpu.core.ThreadSafetyGuard;
import com.pz4cpu.telemetry.PerformanceMonitor;
import zombie.characters.IsoPlayer;
import zombie.core.math.PZMath;
import zombie.iso.IsoChunk;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.util.CappedConcurrentQueue;
import zombie.vehicles.BaseVehicle;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pillar 5: Adaptive Distance-Prioritized Chunk Stream Pacer.
 *
 * Solves vanilla Build 42's unpaced map-loading frame freezes in {@code IsoChunkMap.updateInternal()},
 * which otherwise drains multiple {@code IsoChunk.doLoadGridsquare()} calls back-to-back in a single
 * MainThread frame (causing 40-145ms stutters and 700+ MB/s allocation bursts while driving/exploring).
 *
 * Features:
 * - Look-ahead priority ordering: chunks closest to the player and ahead of driving/walking velocity
 *   are ingested FIRST so the player never runs/drives into an unloaded void.
 * - Adaptive per-frame MainThread budget (default 3.0 ms base -> up to 8.0 ms under heavy backlog),
 *   always guaranteeing >= 1 chunk per frame + immediate ingestion of player-adjacent urgent chunks.
 * - Multiplayer safety: any chunk waiting > 150 ms in MP is ingested immediately so server square
 *   updates are never dropped.
 * - 100% Viewpoint 0.1.7 cooperative: automatically yields when Viewpoint's first-person
 *   {@code viewpoint.game.ChunkLoads.taking()} is active, and handles Isometric & all non-Viewpoint games.
 */
public final class ChunkStreamPacer {

    private static final int URGENT_CHUNKS_RADIUS = 2;
    private static final long MP_MAX_WAIT_NANOS = 150_000_000L; // 150 ms max hold in multiplayer
    private static final int ARRIVAL_TRACK_CAP = 128;

    private static volatile boolean vpChecked = false;
    private static MethodHandle VP_chunkLoadsTaking;

    private final EngineConfig config;
    private final SmartCacheManager caches;
    private final ThreadSafetyGuard guard;
    private final PerformanceMonitor monitor;

    private final ArrayList<IsoChunk> waitingBuf = new ArrayList<>(64);

    // Lightweight fixed-size arrival tracker (zero HashMap/Long boxing!)
    private final IsoChunk[] trackedChunks = new IsoChunk[ARRIVAL_TRACK_CAP];
    private final long[] trackedFirstSeenNs = new long[ARRIVAL_TRACK_CAP];
    private int trackedCount = 0;

    // Per-frame state (MainThread only)
    private boolean insideChunkMapUpdate = false;
    private long passStartNs = 0L;
    private int chunksTakenThisPass = 0;
    private int playerWx = 0;
    private int playerWy = 0;
    private float targetWx = 0.0F;
    private float targetWy = 0.0F;
    private boolean hasPlayerPos = false;

    // Telemetry counters
    private final AtomicLong totalIngested = new AtomicLong(0L);
    private final AtomicLong totalDeferred = new AtomicLong(0L);
    private volatile int lastWaitingCount = 0;

    public ChunkStreamPacer(
        EngineConfig config,
        SmartCacheManager caches,
        ThreadSafetyGuard guard,
        PerformanceMonitor monitor
    ) {
        this.config = config;
        this.caches = caches;
        this.guard = guard;
        this.monitor = monitor;
    }

    private static boolean isViewpointTakingChunks() {
        if (!vpChecked) {
            vpChecked = true;
            try {
                Class<?> cls = Class.forName("viewpoint.game.ChunkLoads");
                VP_chunkLoadsTaking = MethodHandles.publicLookup().findStatic(
                    cls, "taking", MethodType.methodType(boolean.class)
                );
            } catch (Throwable ignored) {
                VP_chunkLoadsTaking = null;
            }
        }
        MethodHandle mh = VP_chunkLoadsTaking;
        if (mh == null) return false;
        try {
            return (boolean) mh.invokeExact();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean isAvailable() {
        return !GameServer.server
            && config.isChunkStreamPacer()
            && guard.isFeatureHealthy(ThreadSafetyGuard.Feature.CHUNK_PACER);
    }

    /**
     * Called from {@code @Patch.OnEnter} of {@code IsoChunkMap.update()}.
     */
    public void beginChunkMapUpdate() {
        passStartNs = System.nanoTime();
        chunksTakenThisPass = 0;
        insideChunkMapUpdate = true;
        snapshotPlayerLookAhead();
    }

    /**
     * Called from {@code @Patch.OnExit} of {@code IsoChunkMap.update()}.
     */
    public void endChunkMapUpdate() {
        insideChunkMapUpdate = false;
        long elapsed = System.nanoTime() - passStartNs;
        int waiting = 0;
        try {
            waiting = IsoChunk.loadGridSquare.size();
        } catch (Throwable ignored) {
        }
        lastWaitingCount = waiting;
        monitor.recordChunkMapPass(elapsed, chunksTakenThisPass, waiting);
    }

    private void snapshotPlayerLookAhead() {
        hasPlayerPos = false;
        try {
            IsoPlayer p = IsoPlayer.getInstance();
            if (p == null) return;
            float px = p.getX();
            float py = p.getY();
            playerWx = PZMath.fastfloor(px) >> 3; // Build 42 chunk size = 8 squares
            playerWy = PZMath.fastfloor(py) >> 3;
            float lookAheadChunks = 1.5F;
            BaseVehicle veh = p.getVehicle();
            if (veh != null && p.isDriving()) {
                float speedKmh = Math.abs(veh.getCurrentSpeedKmHour());
                lookAheadChunks = Math.min(5.0F, 1.5F + speedKmh * 0.05F);
            }
            targetWx = (px * 0.125F) + p.getForwardDirectionX() * lookAheadChunks;
            targetWy = (py * 0.125F) + p.getForwardDirectionY() * lookAheadChunks;
            hasPlayerPos = true;
        } catch (Throwable ignored) {
            hasPlayerPos = false;
        }
    }

    /**
     * Called from {@code @Patch.OnEnter(skipOn = true)} of {@code CappedConcurrentQueue.poll()}.
     * Returns {@code true} ONLY when PZ4CPU should take over chunk selection for this poll.
     */
    public boolean shouldPacePoll(CappedConcurrentQueue<?> queue) {
        if (!insideChunkMapUpdate || queue != IsoChunk.loadGridSquare) {
            return false;
        }
        if (!isAvailable()) {
            return false;
        }
        // Yield 100% cleanly when Viewpoint 0.1.7's first-person ChunkLoads is pacing chunks
        if (isViewpointTakingChunks()) {
            return false;
        }
        return true;
    }

    /**
     * Selects the highest-priority ready chunk within our frame-time budget, or returns {@code null}
     * to defer remaining non-urgent chunks cleanly to the next frame.
     */
    public IsoChunk selectNextPacedChunk() {
        try {
            CappedConcurrentQueue<IsoChunk> q = IsoChunk.loadGridSquare;
            waitingBuf.clear();
            q.copyTo(waitingBuf);
            int waiting = waitingBuf.size();
            if (waiting == 0) {
                trackedCount = 0;
                return null;
            }

            long now = System.nanoTime();
            boolean isMpClient = GameClient.client;
            updateArrivalTracker(now, waiting);

            // Pick closest chunk to player's projected travel position (and detect urgent/overdue chunks)
            int bestIdx = 0;
            float bestDistSq = Float.MAX_VALUE;
            boolean bestUrgent = false;
            boolean bestOverdue = false;

            for (int i = 0; i < waiting; i++) {
                IsoChunk c = waitingBuf.get(i);
                if (c == null) continue;

                boolean overdue = isMpClient && (now - firstSeenNanos(c, now)) >= MP_MAX_WAIT_NANOS;
                boolean urgent = false;
                float distSq = (float) i;
                if (hasPlayerPos) {
                    int cheb = Math.max(Math.abs(c.wx - playerWx), Math.abs(c.wy - playerWy));
                    urgent = cheb <= URGENT_CHUNKS_RADIUS;
                    float dx = (c.wx + 0.5F) - targetWx;
                    float dy = (c.wy + 0.5F) - targetWy;
                    distSq = dx * dx + dy * dy;
                }

                // Priority order: overdue MP > urgent near-player > closest to projected travel path
                boolean better;
                if (overdue != bestOverdue) {
                    better = overdue;
                } else if (urgent != bestUrgent) {
                    better = urgent;
                } else {
                    better = distSq < bestDistSq;
                }
                if (better) {
                    bestIdx = i;
                    bestDistSq = distSq;
                    bestUrgent = urgent;
                    bestOverdue = overdue;
                }
            }

            // Evaluate adaptive frame-time budget
            double elapsedMs = (now - passStartNs) / 1_000_000.0;
            double baseMs = config.getChunkBudgetBaseMs();
            double maxMs = config.getChunkBudgetMaxMs();
            double budgetMs = Math.min(maxMs, baseMs + waiting * 0.12);

            boolean allow = (chunksTakenThisPass == 0)
                || bestUrgent
                || bestOverdue
                || (elapsedMs < budgetMs);

            if (!allow) {
                totalDeferred.incrementAndGet();
                waitingBuf.clear();
                return null;
            }

            IsoChunk chosen = waitingBuf.get(bestIdx);
            waitingBuf.clear();

            if (chosen != null && q.remove(chosen)) {
                removeTracked(chosen);
                chunksTakenThisPass++;
                totalIngested.incrementAndGet();
                caches.invalidateWorldGeometry();
                return chosen;
            }

            // Fallback in rare race with another remover
            IsoChunk fallback = q.poll();
            if (fallback != null) {
                removeTracked(fallback);
                chunksTakenThisPass++;
                totalIngested.incrementAndGet();
                caches.invalidateWorldGeometry();
            }
            return fallback;
        } catch (Throwable t) {
            guard.recordFailure(ThreadSafetyGuard.Feature.CHUNK_PACER, t);
            waitingBuf.clear();
            return IsoChunk.loadGridSquare.poll();
        }
    }

    private void updateArrivalTracker(long now, int waiting) {
        // Prune entries no longer in waitingBuf when count grows
        if (trackedCount > 0) {
            int write = 0;
            for (int i = 0; i < trackedCount; i++) {
                IsoChunk tc = trackedChunks[i];
                if (tc != null && containsRef(tc, waiting)) {
                    trackedChunks[write] = tc;
                    trackedFirstSeenNs[write] = trackedFirstSeenNs[i];
                    write++;
                }
            }
            for (int i = write; i < trackedCount; i++) {
                trackedChunks[i] = null;
            }
            trackedCount = write;
        }
        for (int i = 0; i < waiting && trackedCount < ARRIVAL_TRACK_CAP; i++) {
            IsoChunk c = waitingBuf.get(i);
            if (c != null && indexOfTracked(c) < 0) {
                trackedChunks[trackedCount] = c;
                trackedFirstSeenNs[trackedCount] = now;
                trackedCount++;
            }
        }
    }

    private boolean containsRef(IsoChunk target, int waiting) {
        for (int i = 0; i < waiting; i++) {
            if (waitingBuf.get(i) == target) return true;
        }
        return false;
    }

    private int indexOfTracked(IsoChunk c) {
        for (int i = 0; i < trackedCount; i++) {
            if (trackedChunks[i] == c) return i;
        }
        return -1;
    }

    private long firstSeenNanos(IsoChunk c, long now) {
        int idx = indexOfTracked(c);
        return idx >= 0 ? trackedFirstSeenNs[idx] : now;
    }

    private void removeTracked(IsoChunk c) {
        int idx = indexOfTracked(c);
        if (idx >= 0) {
            int last = trackedCount - 1;
            trackedChunks[idx] = trackedChunks[last];
            trackedFirstSeenNs[idx] = trackedFirstSeenNs[last];
            trackedChunks[last] = null;
            trackedCount = last;
        }
    }

    public long getTotalIngested() { return totalIngested.get(); }
    public long getTotalDeferred() { return totalDeferred.get(); }
    public int getLastWaitingCount() { return lastWaitingCount; }
}
