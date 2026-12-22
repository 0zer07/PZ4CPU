package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;

/**
 * Hooks {@code zombie.iso.fboRenderChunk.FBORenderCell.renderMovingObjects()} to pre-compute
 * character model lighting in parallel across worker threads before sequential render submission.
 */
@Patch(className = "zombie.iso.fboRenderChunk.FBORenderCell", methodName = "renderMovingObjects", warmUp = true)
public final class Patch_RenderMovingObjects {

    @Patch.OnEnter
    public static void enter() {
        MultiCoreEngine.get().modelLights().precomputeVisibleModelLights();
    }

    @Patch.OnExit
    public static void exit() {
        MultiCoreEngine.get().modelLights().endMovingObjectsPass();
    }
}
