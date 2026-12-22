package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;
import zombie.iso.IsoMovingObject;

/**
 * Hooks {@code zombie.iso.IsoMovingObject.separate()} so active {@code IsoZombie} instances defer
 * pairwise separation impulse computation to the multi-core barrier in {@code Patch_MovingObjectUpdate},
 * while players, animals, vehicles, and pushables execute vanilla separation immediately on MainThread.
 */
@Patch(className = "zombie.iso.IsoMovingObject", methodName = "separate", warmUp = true)
public final class Patch_ZombieSeparate {

    @Patch.OnEnter(skipOn = true)
    public static boolean enter(@Patch.This IsoMovingObject self) {
        return MultiCoreEngine.get().separation().tryDeferSeparate(self);
    }
}
