package com.pz4cpu.workloads.render;

import com.pz4cpu.config.EngineConfig;
import com.pz4cpu.core.DynamicTaskScheduler;
import com.pz4cpu.core.ThreadSafetyGuard;
import com.pz4cpu.telemetry.PerformanceMonitor;
import org.joml.Vector3f;
import zombie.GameTime;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.core.math.PZMath;
import zombie.core.skinnedmodel.ModelManager;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.iso.IsoCamera;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoUtils;
import zombie.iso.IsoWorld;
import zombie.iso.areas.IsoRoom;
import zombie.iso.weather.ClimateManager;
import zombie.network.GameClient;
import zombie.popman.ObjectPool;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;

/**
 * Pillar 3A: Parallel Character Model Light Blending & Zero-Allocation 5-Element Light Sort.
 *
 * Pre-computes {@code ModelInstance.PlayerData.updateLights()} for all visible on-screen characters
 * in parallel right at the start of {@code FBORenderCell.renderMovingObjects()}, before individual
 * {@code IsoSprite.renderActiveModel()} calls execute.
 *
 * Eliminates:
 * 1. Static mutable scratch races in {@code ModelInstance.tempColorInfo/tempColorInfo2} and
 *    {@code IsoGridSquare.interpolateLight}'s 7 static {@code Color} scratch fields (replaced by
 *    100% stack-local bilinear ABGR interpolation!).
 * 2. Per-character {@code Arrays.sort(frameLights, lambda)} TimSort + comparator overhead on a
 *    5-element array (replaced by an inline, allocation-free 5-element insertion sort!).
 * 3. Single-threaded MainThread loop over hundreds of visible zombies during render submission.
 */
public final class ParallelModelLightEngine {

    private static final float INV_255 = 1.0F / 255.0F;

    private static volatile boolean handlesInit = false;
    private static volatile boolean handlesReady = false;
    private static VarHandle PD_frameLights;
    private static VarHandle PD_chosenLights;
    private static VarHandle PD_targetAmbient;
    private static VarHandle PD_pool;

    private final EngineConfig config;
    private final DynamicTaskScheduler scheduler;
    private final ThreadSafetyGuard guard;
    private final PerformanceMonitor monitor;

    private ModelInstance[] batchModels = new ModelInstance[256];
    private ModelInstance.PlayerData[] batchPlayerData = new ModelInstance.PlayerData[256];
    private boolean[] batchNeverDone = new boolean[256];
    private int batchCount = 0;

    // Frame stamp so IsoSprite.renderActiveModel() knows which models were already light-updated this pass
    private long activePassId = 0L;
    private boolean passActive = false;
    // Fast identity table mapping ModelInstance identityHashCode -> activePassId (fixed 4096 slots, zero GC)
    private static final int MARK_CAP = 1 << 12;
    private static final int MARK_MASK = MARK_CAP - 1;
    private final ModelInstance[] markedModels = new ModelInstance[MARK_CAP];
    private final long[] markedPassIds = new long[MARK_CAP];

    public ParallelModelLightEngine(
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

    public static synchronized boolean ensureHandles() {
        if (handlesInit) return handlesReady;
        handlesInit = true;
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            MethodHandles.Lookup pdL = MethodHandles.privateLookupIn(ModelInstance.PlayerData.class, lookup);
            PD_frameLights = pdL.findVarHandle(ModelInstance.PlayerData.class, "frameLights", ModelInstance.FrameLightInfo[].class);
            PD_chosenLights = pdL.findVarHandle(ModelInstance.PlayerData.class, "chosenLights", ArrayList.class);
            PD_targetAmbient = pdL.findVarHandle(ModelInstance.PlayerData.class, "targetAmbient", Vector3f.class);
            Field poolF = ModelInstance.PlayerData.class.getDeclaredField("pool");
            poolF.setAccessible(true);
            PD_pool = pdL.unreflectVarHandle(poolF);
            handlesReady = true;
            return true;
        } catch (Throwable t) {
            System.err.println("[PZ4CPU] ParallelModelLightEngine handle init failed: " + t);
            handlesReady = false;
            return false;
        }
    }

    public boolean isAvailable() {
        return config.isParallelModelLights()
            && guard.isFeatureHealthy(ThreadSafetyGuard.Feature.PARALLEL_MODEL_LIGHTS)
            && ensureHandles();
    }

    /**
     * Called from {@code @Patch.OnEnter} of {@code FBORenderCell.renderMovingObjects()}.
     * Collects visible characters with active 3D models and updates all their light states in parallel.
     */
    @SuppressWarnings("unchecked")
    public void precomputeVisibleModelLights() {
        passActive = false;
        if (!isAvailable()) return;

        long t0 = System.nanoTime();
        try {
            if (IsoWorld.instance == null || IsoWorld.instance.getCell() == null) return;
            final int playerIndex = IsoCamera.frameState.playerIndex;
            if (playerIndex < 0 || playerIndex >= 4) return;

            Set<IsoMovingObject> objectList = IsoWorld.instance.getCell().getObjectList();
            if (objectList == null || objectList.isEmpty()) return;

            ObjectPool<ModelInstance.PlayerData> pdPool = (ObjectPool<ModelInstance.PlayerData>) PD_pool.get();

            batchCount = 0;
            for (IsoMovingObject obj : objectList) {
                if (!(obj instanceof IsoGameCharacter chr)) continue;
                if (obj.getClass() == IsoPlayer.class) continue; // Match FBORenderCell.renderMovingObject skip
                IsoGridSquare sq = chr.getCurrentSquare();
                if (sq == null || !chr.isOnScreen()) continue;
                if (sq.getLightInfo(playerIndex) == null || sq.lighting[playerIndex] == null) continue;
                if (chr.legsSprite == null || !chr.legsSprite.hasActiveModel()) continue;
                ModelManager.ModelSlot slot = chr.legsSprite.modelSlot;
                if (slot == null || slot.model == null || slot.model.character == null) continue;
                // Exclude characters mid-staircase (z frac > 0.2f calls above.lighting.lightInfo() which may hit JNI)
                if (chr.getZ() - PZMath.fastfloor(chr.getZ()) > 0.2F) continue;

                ModelInstance mi = slot.model;
                if (mi.playerData == null) {
                    mi.playerData = new ModelInstance.PlayerData[4];
                }
                boolean neverDone = (mi.playerData[playerIndex] == null);
                if (neverDone) {
                    mi.playerData[playerIndex] = pdPool.alloc();
                }

                ensureCapacity(batchCount + 1);
                batchModels[batchCount] = mi;
                batchPlayerData[batchCount] = mi.playerData[playerIndex];
                batchNeverDone[batchCount] = neverDone;
                batchCount++;
            }

            final int n = batchCount;
            if (n == 0) return;

            final float multiplier = GameTime.getInstance().getMultiplier();
            final boolean isClient = GameClient.client;
            final ModelInstance[] fModels = this.batchModels;
            final ModelInstance.PlayerData[] fPds = this.batchPlayerData;
            final boolean[] fNever = this.batchNeverDone;

            scheduler.executeBatch(DynamicTaskScheduler.WorkloadType.MODEL_LIGHTS, n, (wIdx, start, end) -> {
                for (int i = start; i < end; i++) {
                    updateSinglePlayerData(fModels[i].character, fPds[i], fNever[i], playerIndex, multiplier, isClient);
                }
            });

            // Stamp updated instances for O(1) skip inside ModelInstance.updateLights()
            activePassId++;
            if (activePassId <= 0L) activePassId = 1L;
            for (int i = 0; i < n; i++) {
                ModelInstance mi = fModels[i];
                int slot = (System.identityHashCode(mi) * 0x9E3779B9) & MARK_MASK;
                markedModels[slot] = mi;
                markedPassIds[slot] = activePassId;
                fModels[i] = null;
                fPds[i] = null;
            }
            passActive = true;
        } catch (Throwable t) {
            guard.recordFailure(ThreadSafetyGuard.Feature.PARALLEL_MODEL_LIGHTS, t);
            passActive = false;
        } finally {
            monitor.recordModelLights(System.nanoTime() - t0);
        }
    }

    public void endMovingObjectsPass() {
        passActive = false;
    }

    /**
     * Called from {@code @Patch.OnEnter(skipOn = true)} on {@code ModelInstance.updateLights()}.
     * Returns {@code true} if this {@link ModelInstance} was already light-updated in the current
     * parallel pre-pass.
     */
    public boolean consumeIfAlreadyUpdated(ModelInstance mi) {
        if (!passActive || mi == null) return false;
        int slot = (System.identityHashCode(mi) * 0x9E3779B9) & MARK_MASK;
        if (markedPassIds[slot] == activePassId && markedModels[slot] == mi) {
            markedPassIds[slot] = 0L; // Consume once
            markedModels[slot] = null;
            return true;
        }
        return false;
    }

    /**
     * Thread-safe, zero-static-scratch, zero-Arrays.sort implementation of
     * {@code ModelInstance.PlayerData.updateLights(IsoGameCharacter, boolean)}.
     */
    @SuppressWarnings("unchecked")
    public static void updateSinglePlayerData(
        IsoGameCharacter character,
        ModelInstance.PlayerData pd,
        boolean neverDone,
        int playerIndex,
        float multiplier,
        boolean isClient
    ) {
        ModelInstance.FrameLightInfo[] frameLights = (ModelInstance.FrameLightInfo[]) PD_frameLights.get(pd);
        ArrayList<IsoGridSquare.ResultLight> chosenLights;
        Vector3f targetAmbient;
        Vector3f currentAmbient;
        ModelInstance.EffectLight[] effectLightsMain;

        if (frameLights == null) {
            effectLightsMain = new ModelInstance.EffectLight[5];
            for (int i = 0; i < 5; i++) {
                effectLightsMain[i] = new ModelInstance.EffectLight();
            }
            frameLights = new ModelInstance.FrameLightInfo[5];
            chosenLights = new ArrayList<>(4);
            targetAmbient = new Vector3f();
            currentAmbient = new Vector3f();

            pd.effectLightsMain = effectLightsMain;
            pd.currentAmbient = currentAmbient;
            PD_frameLights.set(pd, frameLights);
            PD_chosenLights.set(pd, chosenLights);
            PD_targetAmbient.set(pd, targetAmbient);
        } else {
            effectLightsMain = pd.effectLightsMain;
            currentAmbient = pd.currentAmbient;
            chosenLights = (ArrayList<IsoGridSquare.ResultLight>) PD_chosenLights.get(pd);
            targetAmbient = (Vector3f) PD_targetAmbient.get(pd);
        }

        for (int i = 0; i < effectLightsMain.length; i++) {
            effectLightsMain[i].radius = -1;
        }
        chosenLights.clear();

        if (character == null) return;
        IsoGridSquare sq = character.getCurrentSquare();
        if (sq == null) return;

        IsoGridSquare.ILighting lighting = sq.lighting[playerIndex];
        if (lighting == null) return;

        int lightCount = Math.min(lighting.resultLightCount(), 4);
        for (int i = 0; i < lightCount; i++) {
            chosenLights.add(lighting.getResultLight(i));
        }

        if (neverDone) {
            for (int i = 0; i < 5; i++) {
                if (frameLights[i] != null) {
                    frameLights[i].active = false;
                }
            }
        }

        // Complete frame lights
        for (int x = 0; x < 5; x++) {
            if (frameLights[x] != null) {
                frameLights[x].foundThisFrame = false;
            }
        }

        for (int i = 0; i < chosenLights.size(); i++) {
            IsoGridSquare.ResultLight cl = chosenLights.get(i);
            int foundIdx = -1;
            for (int x = 0; x < 5; x++) {
                ModelInstance.FrameLightInfo fl = frameLights[x];
                if (fl != null && fl.active && (cl.id != -1 ? cl.id == fl.id : (fl.x == cl.x && fl.y == cl.y && fl.z == cl.z))) {
                    foundIdx = x;
                    break;
                }
            }
            if (foundIdx != -1) {
                ModelInstance.FrameLightInfo fl = frameLights[foundIdx];
                fl.foundThisFrame = true;
                fl.x = cl.x;
                fl.y = cl.y;
                fl.z = cl.z;
                fl.flags = cl.flags;
                fl.radius = cl.radius;
                fl.targetColor.x = cl.r;
                fl.targetColor.y = cl.g;
                fl.targetColor.z = cl.b;
                fl.stage = ModelInstance.FrameLightBlendStatus.In;
            } else {
                for (int x = 0; x < 5; x++) {
                    if (frameLights[x] == null || !frameLights[x].active) {
                        if (frameLights[x] == null) {
                            frameLights[x] = new ModelInstance.FrameLightInfo();
                        }
                        ModelInstance.FrameLightInfo fl = frameLights[x];
                        fl.x = cl.x;
                        fl.y = cl.y;
                        fl.z = cl.z;
                        fl.r = cl.r;
                        fl.g = cl.g;
                        fl.b = cl.b;
                        fl.flags = cl.flags;
                        fl.radius = cl.radius;
                        fl.id = cl.id;
                        fl.currentColor.x = 0.0F;
                        fl.currentColor.y = 0.0F;
                        fl.currentColor.z = 0.0F;
                        fl.targetColor.x = cl.r;
                        fl.targetColor.y = cl.g;
                        fl.targetColor.z = cl.b;
                        fl.stage = ModelInstance.FrameLightBlendStatus.In;
                        fl.active = true;
                        fl.foundThisFrame = true;
                        break;
                    }
                }
            }
        }

        float inv60Mul = 1.0F / (60.0F * multiplier);
        for (int x = 0; x < 5; x++) {
            ModelInstance.FrameLightInfo fl = frameLights[x];
            if (fl != null && fl.active) {
                if (!fl.foundThisFrame) {
                    fl.targetColor.x = 0.0F;
                    fl.targetColor.y = 0.0F;
                    fl.targetColor.z = 0.0F;
                    fl.stage = ModelInstance.FrameLightBlendStatus.Out;
                }
                fl.currentColor.x = step(fl.currentColor.x, fl.targetColor.x, Math.signum(fl.targetColor.x - fl.currentColor.x) * inv60Mul);
                fl.currentColor.y = step(fl.currentColor.y, fl.targetColor.y, Math.signum(fl.targetColor.y - fl.currentColor.y) * inv60Mul);
                fl.currentColor.z = step(fl.currentColor.z, fl.targetColor.z, Math.signum(fl.targetColor.z - fl.currentColor.z) * inv60Mul);
                if (fl.stage == ModelInstance.FrameLightBlendStatus.Out
                    && fl.currentColor.x < 0.01F && fl.currentColor.y < 0.01F && fl.currentColor.z < 0.01F) {
                    fl.active = false;
                }
            }
        }

        // Pure stack-local bilinear ABGR light interpolation (replaces IsoGridSquare.interpolateLight static Colors!)
        float fx = clamp01(character.getX() % 1.0F);
        float fy = clamp01(character.getY() % 1.0F);
        int coltl = lighting.lightverts(0);
        int coltr = lighting.lightverts(1);
        int colbr = lighting.lightverts(2);
        int colbl = lighting.lightverts(3);

        float rTop = (coltl & 0xFF) + ((coltr & 0xFF) - (coltl & 0xFF)) * fx;
        float rBot = (colbl & 0xFF) + ((colbr & 0xFF) - (colbl & 0xFF)) * fx;
        float gTop = ((coltl >>> 8) & 0xFF) + (((coltr >>> 8) & 0xFF) - ((coltl >>> 8) & 0xFF)) * fx;
        float gBot = ((colbl >>> 8) & 0xFF) + (((colbr >>> 8) & 0xFF) - ((colbl >>> 8) & 0xFF)) * fx;
        float bTop = ((coltl >>> 16) & 0xFF) + (((coltr >>> 16) & 0xFF) - ((coltl >>> 16) & 0xFF)) * fx;
        float bBot = ((colbl >>> 16) & 0xFF) + (((colbr >>> 16) & 0xFF) - ((colbl >>> 16) & 0xFF)) * fx;

        targetAmbient.x = (rTop + (rBot - rTop) * fy) * INV_255;
        targetAmbient.y = (gTop + (gBot - gTop) * fy) * INV_255;
        targetAmbient.z = (bTop + (bBot - bTop) * fy) * INV_255;

        float inv10Mul = 1.0F / (10.0F * multiplier);
        currentAmbient.x = step(currentAmbient.x, targetAmbient.x, (targetAmbient.x - currentAmbient.x) * inv10Mul);
        currentAmbient.y = step(currentAmbient.y, targetAmbient.y, (targetAmbient.y - currentAmbient.y) * inv10Mul);
        currentAmbient.z = step(currentAmbient.z, targetAmbient.z, (targetAmbient.z - currentAmbient.z) * inv10Mul);

        if (neverDone) {
            for (int i = 0; i < 5; i++) {
                if (frameLights[i] != null) {
                    frameLights[i].currentColor.set(frameLights[i].targetColor);
                }
            }
            currentAmbient.set(targetAmbient);
        }

        // Compute squared distances & sort 5 lights with inline insertion sort (zero Arrays.sort / lambda overhead!)
        float cx = character.getX();
        float cy = character.getY();
        float cz = character.getZ();
        for (int i = 0; i < 5; i++) {
            ModelInstance.FrameLightInfo fl = frameLights[i];
            if (fl != null) {
                fl.distSq = fl.active
                    ? IsoUtils.DistanceToSquared(cx, cy, cz, fl.x + 0.5F, fl.y + 0.5F, fl.z)
                    : Float.MAX_VALUE;
            }
        }
        insertionSortFrameLights(frameLights);

        // Emit effectLightsMain[0..4] (exact vanilla math)
        for (int i = 0; i < 5; i++) {
            ModelInstance.FrameLightInfo fl = frameLights[i];
            if (fl != null && fl.active) {
                ModelInstance.EffectLight el = effectLightsMain[i];
                int lightFlags = fl.flags;
                if ((lightFlags & 1) != 0) {
                    IsoRoom room = sq.getRoom();
                    if (room == null || room.findRoomLightByID(fl.id) == null) {
                        lightFlags &= -2;
                    }
                }
                if ((lightFlags & 1) != 0) {
                    el.set(cx, cy, PZMath.fastfloor(cz) + 1, fl.currentColor.x * 0.7F, fl.currentColor.y * 0.7F, fl.currentColor.z * 0.7F, fl.radius);
                } else if ((fl.flags & 2) != 0) {
                    el.set(fl.x, fl.y, fl.z, fl.currentColor.x * 2.0F, fl.currentColor.y, fl.currentColor.z, fl.radius);
                } else {
                    el.set(fl.x + 0.5F, fl.y + 0.5F, fl.z + 0.5F, fl.currentColor.x * 0.7F, fl.currentColor.y * 0.7F, fl.currentColor.z * 0.7F, fl.radius);
                }
            }
        }

        if (sq.isOutside() || sq.getRoom() != null) {
            float ambr = currentAmbient.x * 1.7F * 0.25F;
            float ambg = currentAmbient.y * 1.7F * 0.25F;
            float ambb = currentAmbient.z * 1.7F * 0.25F;
            effectLightsMain[3].set(cx - 2.0F, cy - 2.0F, cz + 1.0F, ambr, ambg, ambb, 5000);
            effectLightsMain[4].set(cx + 2.0F, cy + 2.0F, cz + 1.0F, ambr, ambg, ambb, 5000);
        }
    }

    /**
     * Exact total order matching vanilla {@code PlayerData.sortLights}'s comparator, inlined for N=5.
     */
    public static void insertionSortFrameLights(ModelInstance.FrameLightInfo[] arr) {
        for (int i = 1; i < arr.length; i++) {
            ModelInstance.FrameLightInfo key = arr[i];
            int j = i - 1;
            while (j >= 0 && compareFrameLight(arr[j], key) > 0) {
                arr[j + 1] = arr[j];
                j--;
            }
            arr[j + 1] = key;
        }
    }

    private static int compareFrameLight(ModelInstance.FrameLightInfo o1, ModelInstance.FrameLightInfo o2) {
        boolean null1 = o1 == null || o1.radius == -1 || !o1.active;
        boolean null2 = o2 == null || o2.radius == -1 || !o2.active;
        if (null1 && null2) return 0;
        if (null1) return 1;
        if (null2) return -1;
        int s1 = o1.stage.ordinal();
        int s2 = o2.stage.ordinal();
        if (s1 != s2) return s1 < s2 ? -1 : 1;
        return (int) Math.signum(o1.distSq - o2.distSq);
    }

    private static float clamp01(float v) {
        return v < 0.0F ? 0.0F : (v > 1.0F ? 1.0F : v);
    }

    private static float step(float current, float target, float add) {
        if (current < target) {
            return ClimateManager.clamp(0.0F, target, current + add);
        } else if (current > target) {
            return ClimateManager.clamp(target, 1.0F, current + add);
        }
        return current;
    }

    private void ensureCapacity(int needed) {
        if (needed <= batchModels.length) return;
        int cap = Math.max(needed, batchModels.length * 2);
        batchModels = Arrays.copyOf(batchModels, cap);
        batchPlayerData = Arrays.copyOf(batchPlayerData, cap);
        batchNeverDone = Arrays.copyOf(batchNeverDone, cap);
    }
}
