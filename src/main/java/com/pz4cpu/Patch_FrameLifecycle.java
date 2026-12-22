package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;

/**
 * Hooks {@code zombie.GameWindow.frameStep()} to drive per-frame O(1) cache generation
 * invalidation, config hot-reload checks, and authentic frame-time telemetry.
 */
@Patch(className = "zombie.GameWindow", methodName = "frameStep", warmUp = true)
public final class Patch_FrameLifecycle {

    @Patch.OnEnter
    public static void enter() {
        MultiCoreEngine.get().onFrameBegin();
    }

    @Patch.OnExit
    public static void exit() {
        MultiCoreEngine.get().onFrameEnd();
    }
}
