package com.pz4cpu.workloads.physics;

import com.pz4cpu.config.EngineConfig;
import com.pz4cpu.core.DynamicTaskScheduler;
import com.pz4cpu.core.ThreadSafetyGuard;
import com.pz4cpu.telemetry.PerformanceMonitor;
import zombie.CollisionManager;
import zombie.characters.AnimalFootstepManager;
import zombie.characters.AnimalVocalsManager;
import zombie.characters.IsoSurvivor;
import zombie.characters.ZombieFootstepManager;
import zombie.characters.ZombieThumpManager;
import zombie.characters.ZombieVocalsManager;
import zombie.characters.animals.AnimalPopulationManager;
import zombie.iso.FishSplashSoundManager;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoPushableObject;
import zombie.iso.IsoWorld;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pillar 2B: Exact O(1) Swept-AABB Contact Resolver replacing vanilla {@code CollisionManager.PolygonCollision}.
 *
 * Vanilla {@code CollisionManager.resolveContactsInternal()} constructs two axis-aligned bounding
 * boxes as 4-edge {@code Polygon} instances and runs full 8-edge Separating Axis Theorem (SAT)
 * projection (64 dot products, 8 {@code normalize()} sqrts, 16 {@code Center()} calls, plus a
 * heap-allocated {@code new Vector2()} on every contact pair).
 *
 * Since all 8 polygon edge normals of two AABBs are exclusively {@code (+-1, 0)} and {@code (0, +-1)},
 * this resolver computes the mathematically identical {@code intersect}, {@code willIntersect}, and
 * {@code minimumTranslationVector (mtvX, mtvY)} in ~18 scalar float operations with ZERO allocations,
 * and can evaluate large contact lists in parallel across worker threads before committing impulses
 * on the Main Thread.
 */
public final class FastContactResolver {

    private final EngineConfig config;
    private final DynamicTaskScheduler scheduler;
    private final ThreadSafetyGuard guard;
    private final PerformanceMonitor monitor;

    private final ArrayList<IsoPushableObject> scratchPushables = new ArrayList<>(32);
    private boolean[] hitMask = new boolean[256];
    private float[] mtvXArr = new float[256];
    private float[] mtvYArr = new float[256];

    public FastContactResolver(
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
        return config.isFastContactResolver()
            && guard.isFeatureHealthy(ThreadSafetyGuard.Feature.FAST_CONTACTS);
    }

    /**
     * Exact O(1) swept-AABB equivalent of vanilla {@code CollisionManager.PolygonCollision(vel)}
     * for {@code polygonA = [ax1, ay1, ax2, ay2]} and {@code polygonB = [bx1, by1, bx2, by2]}.
     *
     * Returns {@code true} iff {@code willIntersect} is true, writing MTV into {@code outMtv[idx]}.
     */
    public static boolean solveSweptAABB(
        float ax1, float ay1, float ax2, float ay2,
        float bx1, float by1, float bx2, float by2,
        float vx, float vy,
        float[] outMtvX, float[] outMtvY, int idx
    ) {
        // Axis X: edge normals (+1, 0) and (-1, 0)
        float sweepMinAx = vx < 0.0F ? (ax1 + vx) : ax1;
        float sweepMaxAx = vx > 0.0F ? (ax2 + vx) : ax2;
        boolean sweptOverlapX = sweepMinAx <= bx2 && bx1 <= sweepMaxAx;
        if (!sweptOverlapX) {
            return false; // Either early separating-axis break or !willIntersect
        }

        // Axis Y: edge normals (0, +1) and (0, -1)
        float sweepMinAy = vy < 0.0F ? (ay1 + vy) : ay1;
        float sweepMaxAy = vy > 0.0F ? (ay2 + vy) : ay2;
        boolean sweptOverlapY = sweepMinAy <= by2 && by1 <= sweepMaxAy;
        if (!sweptOverlapY) {
            return false;
        }

        // Vanilla checks both +axis and -axis edges (4 edges per box), selecting min overlap on each axis
        float penX = Math.min(sweepMaxAx - bx1, bx2 - sweepMinAx);
        float penY = Math.min(sweepMaxAy - by1, by2 - sweepMinAy);

        // Matches vanilla edge order: Edge 0 normal is (0, +1) [Y axis], Edge 1 normal is (-1, 0) [X axis].
        // Strict '<' in vanilla chooses Y axis on exact tie penX == penY.
        if (penX < penY) {
            float centerDiffX = (ax1 + ax2) - (bx1 + bx2); // 2 * (centerA.x - centerB.x)
            outMtvX[idx] = (centerDiffX < 0.0F) ? -penX : penX;
            outMtvY[idx] = 0.0F;
        } else {
            float centerDiffY = (ay1 + ay2) - (by1 + by2); // 2 * (centerA.y - centerB.y)
            outMtvX[idx] = 0.0F;
            outMtvY[idx] = (centerDiffY < 0.0F) ? -penY : penY;
        }
        return true;
    }

    /**
     * Drop-in replacement for {@code CollisionManager.ResolveContacts()} when enabled.
     * Returns {@code true} if handled, {@code false} to fall back to vanilla.
     */
    public boolean resolveContacts(CollisionManager cm) {
        if (!isAvailable()) {
            return false;
        }
        long t0 = System.nanoTime();
        try {
            // 1. Pushable object impulses (exact vanilla logic)
            scratchPushables.clear();
            List<IsoPushableObject> pol = IsoWorld.instance.currentCell.getPushableObjectList();
            int polSize = pol.size();
            for (int i = 0; i < polSize; i++) {
                IsoPushableObject o = pol.get(i);
                if (o.getImpulsex() != 0.0F || o.getImpulsey() != 0.0F) {
                    if (o.connectList != null) {
                        scratchPushables.add(o);
                    } else {
                        o.setNextX(o.getNextX() + o.getImpulsex());
                        o.setNextY(o.getNextY() + o.getImpulsey());
                        o.setImpulsex(o.getNextX() - o.getX());
                        o.setImpulsey(o.getNextY() - o.getY());
                        o.setNextX(o.getX());
                        o.setNextY(o.getY());
                    }
                }
            }

            for (int n = 0; n < scratchPushables.size(); n++) {
                IsoPushableObject p = scratchPushables.get(n);
                float impulseTotx = 0.0F;
                float impulseToty = 0.0F;
                int cSize = p.connectList.size();
                for (int m = 0; m < cSize; m++) {
                    IsoPushableObject cp = (IsoPushableObject) p.connectList.get(m);
                    impulseTotx += cp.getImpulsex();
                    impulseToty += cp.getImpulsey();
                }
                impulseTotx /= cSize;
                impulseToty /= cSize;
                for (int m = 0; m < cSize; m++) {
                    IsoPushableObject cp = (IsoPushableObject) p.connectList.get(m);
                    cp.setImpulsex(impulseTotx);
                    cp.setImpulsey(impulseToty);
                    int inof = scratchPushables.indexOf(cp);
                    scratchPushables.remove(cp);
                    if (inof <= n) {
                        n--;
                    }
                }
                if (n < 0) n = 0;
            }
            scratchPushables.clear();

            // 2. Swept-AABB contact resolution (parallelized automatically for large contact batches)
            ArrayList<CollisionManager.Contact> contacts = cm.contactMap;
            int numContacts = contacts.size();
            if (numContacts > 0) {
                ensureCapacity(numContacts);
                final boolean[] fHit = this.hitMask;
                final float[] fMtvX = this.mtvXArr;
                final float[] fMtvY = this.mtvYArr;

                scheduler.executeBatch(DynamicTaskScheduler.WorkloadType.CONTACTS, numContacts, (wIdx, start, end) -> {
                    for (int i = start; i < end; i++) {
                        fHit[i] = false;
                        CollisionManager.Contact c = contacts.get(i);
                        IsoMovingObject a = c.a;
                        IsoMovingObject b = c.b;
                        if (Math.abs(a.getZ() - b.getZ()) > 0.3F) continue;

                        float vx = a.getNextX() - a.getX();
                        float vy = a.getNextY() - a.getY();
                        float v2x = b.getNextX() - b.getX();
                        float v2y = b.getNextY() - b.getY();
                        if (vx == 0.0F && vy == 0.0F && v2x == 0.0F && v2y == 0.0F
                            && a.getImpulsex() == 0.0F && a.getImpulsey() == 0.0F
                            && b.getImpulsex() == 0.0F && b.getImpulsey() == 0.0F) {
                            continue;
                        }

                        float aw = a.getWidth();
                        float bw = b.getWidth();
                        float ax = a.getX(), ay = a.getY();
                        float bx = b.getX(), by = b.getY();
                        fHit[i] = solveSweptAABB(
                            ax - aw, ay - aw, ax + aw, ay + aw,
                            bx - bw, by - bw, bx + bw, by + bw,
                            vx, vy, fMtvX, fMtvY, i
                        );
                    }
                });

                // Commit collisions & impulses sequentially on MainThread
                for (int i = 0; i < numContacts; i++) {
                    if (!fHit[i]) continue;
                    CollisionManager.Contact c = contacts.get(i);
                    IsoMovingObject a = c.a;
                    IsoMovingObject b = c.b;
                    float mx = fMtvX[i];
                    float my = fMtvY[i];

                    a.collideWith(b);
                    b.collideWith(a);
                    float wa = a.getWeight(mx, my);
                    float wb = b.getWeight(mx, my);
                    float weightDelta = 1.0F - wa / (wa + wb);

                    if (a instanceof IsoPushableObject po && b instanceof IsoSurvivor surv) {
                        surv.collidedWithPushable = true;
                        surv.collidePushable = po;
                    } else if (b instanceof IsoPushableObject po && a instanceof IsoSurvivor surv) {
                        surv.collidedWithPushable = true;
                        surv.collidePushable = po;
                    }

                    if (a instanceof IsoPushableObject po && po.connectList != null) {
                        ArrayList<IsoPushableObject> cl = po.connectList;
                        for (int j = 0; j < cl.size(); j++) {
                            IsoPushableObject p = cl.get(j);
                            p.setImpulsex(p.getImpulsex() + mx * weightDelta);
                            p.setImpulsey(p.getImpulsey() + my * weightDelta);
                        }
                    } else {
                        a.setImpulsex(a.getImpulsex() + mx * weightDelta);
                        a.setImpulsey(a.getImpulsey() + my * weightDelta);
                    }

                    float invWeight = 1.0F - weightDelta;
                    if (b instanceof IsoPushableObject po && po.connectList != null) {
                        ArrayList<IsoPushableObject> cl = po.connectList;
                        for (int j = 0; j < cl.size(); j++) {
                            IsoPushableObject p = cl.get(j);
                            p.setImpulsex(p.getImpulsex() - mx * invWeight);
                            p.setImpulsey(p.getImpulsey() - my * invWeight);
                        }
                    } else {
                        b.setImpulsex(b.getImpulsex() - mx * invWeight);
                        b.setImpulsey(b.getImpulsey() - my * invWeight);
                    }
                }
            }

            // 3. Sound / animal managers invoked at the tail of vanilla resolveContactsInternal()
            AnimalPopulationManager.getInstance().update();
            AnimalVocalsManager.instance.update();
            AnimalFootstepManager.instance.update();
            IsoMovingObject.treeSoundMgr.update();
            FishSplashSoundManager.instance.update();
            ZombieFootstepManager.instance.update();
            ZombieThumpManager.instance.update();
            ZombieVocalsManager.instance.update();
            return true;
        } catch (Throwable t) {
            guard.recordFailure(ThreadSafetyGuard.Feature.FAST_CONTACTS, t);
            return false;
        } finally {
            monitor.recordContacts(System.nanoTime() - t0);
        }
    }

    private void ensureCapacity(int needed) {
        if (needed <= hitMask.length) return;
        int cap = Math.max(needed, hitMask.length * 2);
        hitMask = Arrays.copyOf(hitMask, cap);
        mtvXArr = Arrays.copyOf(mtvXArr, cap);
        mtvYArr = Arrays.copyOf(mtvYArr, cap);
    }
}
