package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;

/**
 * Lightweight MainThread phase timer for {@code zombie.iso.IsoCell.update()} so telemetry
 * breaks down exact World/Cell update cost vs Chunk Loading vs Render Submission.
 */
@Patch(className = "zombie.iso.IsoCell", methodName = "update", warmUp = true)
public final class Patch_CellUpdateTiming {

    @Patch.OnEnter
    public static void enter(@Patch.Local("pz4cpuCellStart") long startNs) {
        startNs = System.nanoTime();
    }

    @Patch.OnExit
    public static void exit(@Patch.Local("pz4cpuCellStart") long startNs) {
        MultiCoreEngine.get().monitor().recordCellUpdate(System.nanoTime() - startNs);
    }
}
