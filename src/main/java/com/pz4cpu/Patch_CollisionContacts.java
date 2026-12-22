package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;
import zombie.CollisionManager;

/**
 * Hooks {@code zombie.CollisionManager.ResolveContacts()} to replace 8-edge SAT polygon collision
 * on axis-aligned entity boxes with exact O(1) zero-allocation swept-AABB resolution (and parallel
 * evaluation for large contact batches).
 */
@Patch(className = "zombie.CollisionManager", methodName = "ResolveContacts", warmUp = true)
public final class Patch_CollisionContacts {

    @Patch.OnEnter(skipOn = true)
    public static boolean enter(@Patch.This CollisionManager self) {
        return MultiCoreEngine.get().contacts().resolveContacts(self);
    }
}
