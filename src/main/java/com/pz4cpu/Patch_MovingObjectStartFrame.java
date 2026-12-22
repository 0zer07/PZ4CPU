package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;
import zombie.MovingObjectUpdateScheduler;

/**
 * Hooks {@code zombie.MovingObjectUpdateScheduler.startFrame()} to classify moving objects
 * into simulation level buckets using sqrt-free parallel distance evaluation and populate
 * {@code FrameDistanceCache}.
 */
@Patch(className = "zombie.MovingObjectUpdateScheduler", methodName = "startFrame", warmUp = true)
public final class Patch_MovingObjectStartFrame {

    @Patch.OnEnter(skipOn = true)
    public static boolean enter(@Patch.This MovingObjectUpdateScheduler self) {
        return MultiCoreEngine.get().buckets().tryStartFrame(self);
    }
}
