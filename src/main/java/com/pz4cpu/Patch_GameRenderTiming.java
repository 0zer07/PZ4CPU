package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;

/**
 * Lightweight MainThread phase timer for {@code zombie.GameWindow.renderInternal()} so telemetry
 * reveals exact MainThread render-submission / isometric FBO chunk-baking cost per frame.
 */
@Patch(className = "zombie.GameWindow", methodName = "renderInternal", warmUp = true)
public final class Patch_GameRenderTiming {

    @Patch.OnEnter
    public static void enter(@Patch.Local("pz4cpuRenderStart") long startNs) {
        startNs = System.nanoTime();
    }

    @Patch.OnExit
    public static void exit(@Patch.Local("pz4cpuRenderStart") long startNs) {
        MultiCoreEngine.get().monitor().recordRenderSubmit(System.nanoTime() - startNs);
    }
}
