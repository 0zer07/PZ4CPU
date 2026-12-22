package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;

/**
 * Hooks {@code zombie.MovingObjectUpdateSchedulerUpdateBucket.postupdate(int)} to bracket
 * deferred zombie skeletal animation collection and flush the parallel worker barrier before
 * {@code postupdate()} returns.
 */
@Patch(className = "zombie.MovingObjectUpdateSchedulerUpdateBucket", methodName = "postupdate", warmUp = true)
public final class Patch_MovingObjectPostUpdate {

    @Patch.OnEnter
    public static void enter() {
        MultiCoreEngine.get().animation().beginBucket();
    }

    @Patch.OnExit
    public static void exit() {
        MultiCoreEngine.get().animation().flushBucket();
    }
}
