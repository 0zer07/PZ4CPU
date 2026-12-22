package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;
import zombie.core.skinnedmodel.animation.AnimationPlayer;

/**
 * Hooks {@code zombie.core.skinnedmodel.animation.AnimationPlayer.Update(float)} (1-arg overload only).
 * During an active {@code postupdate} bucket, eligible {@code IsoZombie} skeletons run
 * {@code TickCurrentTime} on MainThread and defer heavy 60-bone pose/SLERP/twist/matrix math
 * to the multi-core worker barrier.
 *
 * Viewpoint 0.1.7 compatible: {@code IsoPlayer} is never deferred, and Viewpoint does not patch
 * {@code AnimationPlayer.Update(float)}.
 */
@Patch(className = "zombie.core.skinnedmodel.animation.AnimationPlayer", methodName = "Update", warmUp = true, strictMatch = true)
public final class Patch_AnimationPlayerUpdate {

    @Patch.OnEnter(skipOn = true)
    public static boolean enter(@Patch.This AnimationPlayer self, @Patch.Argument(0) float deltaT) {
        return MultiCoreEngine.get().animation().tryDeferUpdate(self, deltaT);
    }
}
