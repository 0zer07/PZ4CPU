package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;
import zombie.core.skinnedmodel.model.ModelInstance;

/**
 * Hooks {@code zombie.core.skinnedmodel.model.ModelInstance.updateLights()} to skip redundant
 * MainThread light computation for characters already updated during the current parallel
 * {@code FBORenderCell.renderMovingObjects()} pre-pass.
 */
@Patch(className = "zombie.core.skinnedmodel.model.ModelInstance", methodName = "updateLights", warmUp = true)
public final class Patch_ModelInstanceUpdateLights {

    @Patch.OnEnter(skipOn = true)
    public static boolean enter(@Patch.This ModelInstance self) {
        return MultiCoreEngine.get().modelLights().consumeIfAlreadyUpdated(self);
    }
}
