package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;

/**
 * Hooks {@code zombie.MovingObjectUpdateScheduler.update()} to collect deferred zombie separation
 * requests during the update loop and execute the parallel horde separation barrier right before
 * {@code CollisionManager.ResolveContacts()}.
 */
@Patch(className = "zombie.MovingObjectUpdateScheduler", methodName = "update", warmUp = true)
public final class Patch_MovingObjectUpdate {

    @Patch.OnEnter
    public static void enter() {
        MultiCoreEngine.get().separation().beginUpdate();
    }

    @Patch.OnExit
    public static void exit() {
        MultiCoreEngine.get().separation().flushUpdate();
    }
}
