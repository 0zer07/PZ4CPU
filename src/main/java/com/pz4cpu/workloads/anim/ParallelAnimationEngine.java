package com.pz4cpu.workloads.anim;

import com.pz4cpu.config.EngineConfig;
import com.pz4cpu.core.DynamicTaskScheduler;
import com.pz4cpu.core.ThreadSafetyGuard;
import com.pz4cpu.telemetry.PerformanceMonitor;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoZombie;
import zombie.core.PerformanceSettings;
import zombie.core.math.PZMath;
import zombie.core.skinnedmodel.animation.AnimationMultiTrack;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.animation.AnimationTrack;
import zombie.debug.DebugOptions;
import zombie.network.GameServer;
import zombie.network.ServerGUI;
import zombie.util.StringUtils;

import java.util.Arrays;
import java.util.List;

import static com.pz4cpu.workloads.anim.AnimReflectionBridge.*;

/**
 * Pillar 1: Parallel Zombie Skeletal Animation Engine.
 *
 * Lifecycle per {@code MovingObjectUpdateSchedulerUpdateBucket.postupdate(frameCounter)}:
 * 1. {@link #beginBucket()} enables deferred collection on MainThread.
 * 2. When {@code AnimationPlayer.Update(deltaT)} fires for an eligible {@link IsoZombie}:
 *    - MainThread runs {@code TickCurrentTime(deltaT)} on every track so all {@code IAnimListener}
 *      callbacks execute strictly on MainThread in exact vanilla order.
 *    - The player reference and {@code deltaT} are appended to a flat reusable batch buffer,
 *      returning {@code true} to skip synchronous single-threaded pose evaluation.
 * 3. {@link #flushBucket()} dispatches all collected zombie skeletons in parallel across the
 *    {@link DynamicTaskScheduler} / {@link com.pz4cpu.core.WorkerPool} before {@code postupdate()} returns.
 *
 * Strictly excluded (run immediately on MainThread via vanilla path for 100% safety & Viewpoint compatibility):
 * - {@code IsoPlayer}, {@code IsoAnimal}, {@code BaseVehicle}
 * - Ragdolling zombies (native Bullet physics)
 * - Animation-recording zombies
 * - Zombies with reparented bones, dismembered bones, parentPlayer, sharedSkeleRepo, poseAdjustments,
 *   or {@code trackTimeToVariable}
 */
public final class ParallelAnimationEngine {

    private final EngineConfig config;
    private final DynamicTaskScheduler scheduler;
    private final ThreadSafetyGuard guard;
    private final PerformanceMonitor monitor;

    private boolean collecting = false;
    private volatile boolean yieldedToViewpoint = false;
    private AnimationPlayer[] batchPlayers = new AnimationPlayer[512];
    private float[] batchDeltas = new float[512];
    private int batchCount = 0;

    public ParallelAnimationEngine(
        EngineConfig config,
        DynamicTaskScheduler scheduler,
        ThreadSafetyGuard guard,
        PerformanceMonitor monitor
    ) {
        this.config = config;
        this.scheduler = scheduler;
        this.guard = guard;
        this.monitor = monitor;
    }

    public boolean isAvailable() {
        return config.isParallelAnimation()
            && guard.isFeatureHealthy(ThreadSafetyGuard.Feature.PARALLEL_ANIMATION)
            && AnimReflectionBridge.ensureInitialized();
    }

    public boolean isYieldedToViewpoint() {
        return yieldedToViewpoint;
    }

    public void beginBucket() {
        if (!isAvailable()) {
            collecting = false;
            yieldedToViewpoint = false;
            batchCount = 0;
            return;
        }
        // If Viewpoint 0.1.7's own multi-core SkeletonPort is actively posing zombie skeletons,
        // yield cleanly instead of competing for the same AnimationPlayer instances.
        if (AnimReflectionBridge.isViewpointSkeletonPortActive()) {
            collecting = false;
            yieldedToViewpoint = true;
            batchCount = 0;
            return;
        }
        yieldedToViewpoint = false;
        batchCount = 0;
        collecting = true;
    }

    /**
     * Called from {@code @Patch.OnEnter(skipOn = true)} on {@code AnimationPlayer.Update(float deltaT)}.
     * Returns {@code true} if the animation pose math was deferred to the parallel batch,
     * or {@code false} to let vanilla {@code AnimationPlayer.Update(deltaT)} run immediately.
     */
    public boolean tryDeferUpdate(AnimationPlayer ap, float deltaT) {
        if (!collecting || ap == null) {
            return false;
        }
        try {
            if (!isEligibleForParallel(ap)) {
                return false;
            }

            // Execute TickCurrentTime on MainThread so all IAnimListener events fire deterministically on MainThread
            AnimationMultiTrack multiTrack = ap.getMultiTrack();
            List<AnimationTrack> tracks = multiTrack.getTracks();
            for (int n = 0; n < tracks.size(); n++) {
                AnimationTrack track = tracks.get(n);
                if (track.currentClip == null) {
                    multiTrack.removeTrackAt(n);
                    n--;
                    continue;
                }
                if (deltaT > 0.0F) {
                    AT_tickCurrentTime.invokeExact(track, deltaT);
                }
                if (track.currentClip == null) {
                    multiTrack.removeTrackAt(n);
                    n--;
                }
            }

            if (multiTrack.getTrackCount() == 0) {
                return true; // Nothing left to pose-evaluate
            }

            // Append to flat reusable batch buffer
            if (batchCount >= batchPlayers.length) {
                int nextCap = batchPlayers.length * 2;
                batchPlayers = Arrays.copyOf(batchPlayers, nextCap);
                batchDeltas = Arrays.copyOf(batchDeltas, nextCap);
            }
            batchPlayers[batchCount] = ap;
            batchDeltas[batchCount] = deltaT;
            batchCount++;
            return true;
        } catch (Throwable t) {
            guard.recordFailure(ThreadSafetyGuard.Feature.PARALLEL_ANIMATION, t);
            return false;
        }
    }

    private boolean isEligibleForParallel(AnimationPlayer ap) {
        // Only offload standard IsoZombie skeletons; keep IsoPlayer (Viewpoint!) & animals on MainThread
        IsoGameCharacter chr = ap.getIsoGameCharacter();
        if (!(chr instanceof IsoZombie zombie)) {
            return false;
        }
        if (zombie.getReanimatedPlayer() != null) {
            return false;
        }
        if (!ap.updateBones || ap.parentPlayer != null || ap.isRecording()) {
            return false;
        }
        if (!ap.dismembered.isEmpty()) {
            return false;
        }
        if (!ap.isReady()) {
            return false;
        }
        if (ap.isRagdolling()) {
            return false;
        }
        if (!getReparentedBindings(ap).isEmpty()) {
            return false;
        }

        AnimationMultiTrack multiTrack = ap.getMultiTrack();
        List<AnimationTrack> tracks = multiTrack.getTracks();
        int tc = tracks.size();
        if (tc == 0) {
            return false;
        }

        // Exact vanilla determineCurrentSharedSkeleTrack() guard:
        // IsoZombie ALWAYS attaches m_sharedSkeleRepo, so only skip when vanilla will actually hit
        // the O(1) pre-baked SharedSkeleAnimationTrack fast-path (single unblended, untwisted track).
        // All blending, turning, attacking, lunging, crawling, and multi-track zombies parallelize!
        if (AP_sharedSkeleAnimationRepo.get(ap) != null
            && !ap.doBlending
            && DebugOptions.instance.animation.sharedSkeles.enabled.getValue()
            && tc == 1
            && PZMath.equal((float) AP_twistAngle.get(ap), 0.0F, 114.59155F)
            && PZMath.equal(tracks.get(0).getBlendFieldWeight(), 0.0F, 0.1F)) {
            return false;
        }

        for (int i = 0; i < tc; i++) {
            AnimationTrack tr = tracks.get(i);
            if (tr.currentClip == null || tr.isRagdoll()) {
                return false;
            }
            if (!StringUtils.isNullOrEmpty(tr.trackTimeToVariable)) {
                return false;
            }
            Object adj = AT_poseAdjustments.get(tr);
            if (adj != null && !((zombie.util.list.IntMap<?>) adj).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Evaluates all deferred zombie skeletons in parallel across worker threads, blocking at
     * the barrier before {@code postupdate()} returns.
     */
    public void flushBucket() {
        collecting = false;
        final int count = batchCount;
        if (count == 0) {
            return;
        }
        batchCount = 0;

        final AnimationPlayer[] players = this.batchPlayers;
        final float[] deltas = this.batchDeltas;

        // Snapshot immutable frame options once on MainThread (avoid DebugOptions reads per bone)
        final boolean interpolateAnims = PerformanceSettings.interpolateAnims;
        final boolean noBoneTwists = DebugOptions.instance.character.debug.animate.noBoneTwists.getValue();
        final boolean deferredRotOnly = DebugOptions.instance.character.debug.animate.deferredRotationsOnly.getValue();
        final boolean zeroCounterRotBone = DebugOptions.instance.character.debug.animate.zeroCounterRotationBone.getValue();
        final boolean isServerNoGui = GameServer.server && !ServerGUI.isCreated();

        long t0 = System.nanoTime();
        try {
            scheduler.executeBatch(DynamicTaskScheduler.WorkloadType.ANIMATION, count, (workerIdx, start, end) -> {
                AnimScratch scratch = AnimScratch.LOCAL.get();
                for (int i = start; i < end; i++) {
                    AnimationPlayer ap = players[i];
                    if (ap != null) {
                        FastBoneMath.evaluateAnimationPlayer(
                            ap, deltas[i], interpolateAnims, noBoneTwists,
                            deferredRotOnly, zeroCounterRotBone, isServerNoGui, scratch
                        );
                        players[i] = null; // Clear reference for GC hygiene
                    }
                }
            });
        } catch (Throwable t) {
            guard.recordFailure(ThreadSafetyGuard.Feature.PARALLEL_ANIMATION, t);
            // Clear any remaining refs cleanly
            Arrays.fill(players, 0, count, null);
        } finally {
            monitor.recordAnimation(System.nanoTime() - t0, count);
        }
    }

    /**
     * Direct benchmark entry point to evaluate an explicit array of {@link AnimationPlayer} instances
     * in parallel across the worker pool.
     */
    public void evaluateBatchDirect(AnimationPlayer[] players, float deltaT) {
        final int count = players.length;
        if (count == 0) return;
        AnimReflectionBridge.ensureInitialized();
        scheduler.executeBatch(DynamicTaskScheduler.WorkloadType.ANIMATION, count, (workerIdx, start, end) -> {
            AnimScratch scratch = AnimScratch.LOCAL.get();
            for (int i = start; i < end; i++) {
                FastBoneMath.evaluateAnimationPlayer(
                    players[i], deltaT, true, false, false, false, false, scratch
                );
            }
        });
    }
}
