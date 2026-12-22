package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;
import zombie.util.CappedConcurrentQueue;

/**
 * Hooks {@code zombie.util.CappedConcurrentQueue.poll()} strictly for {@code IsoChunk.loadGridSquare}
 * during {@code IsoChunkMap.update()} when Viewpoint's first-person pacer is NOT active.
 * Selects the closest/look-ahead chunk within the per-frame MainThread budget to prevent
 * 40-145ms multi-chunk ingestion freezes during driving and map exploration.
 */
@Patch(className = "zombie.util.CappedConcurrentQueue", methodName = "poll", warmUp = true)
public final class Patch_ChunkQueuePoll {

    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.This CappedConcurrentQueue<?> self,
        @Patch.Local("pz4cpuPaced") boolean paced
    ) {
        boolean take = MultiCoreEngine.get().chunkPacer().shouldPacePoll(self);
        paced = take;
        return take;
    }

    @Patch.OnExit
    public static void exit(
        @Patch.Local("pz4cpuPaced") boolean paced,
        @Patch.Return(readOnly = false) Object result
    ) {
        if (paced) {
            result = MultiCoreEngine.get().chunkPacer().selectNextPacedChunk();
        }
    }
}
