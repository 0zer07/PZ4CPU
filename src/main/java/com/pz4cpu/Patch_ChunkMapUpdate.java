package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import me.zed_0xff.zombie_buddy.Patch;

/**
 * Hooks {@code zombie.iso.IsoChunkMap.update()} to bracket our adaptive Chunk Stream Pacer
 * and measure exact MainThread chunk-ingestion time ({@code chunk_ms}).
 */
@Patch(className = "zombie.iso.IsoChunkMap", methodName = "update", warmUp = true)
public final class Patch_ChunkMapUpdate {

    @Patch.OnEnter
    public static void enter() {
        MultiCoreEngine.get().chunkPacer().beginChunkMapUpdate();
    }

    @Patch.OnExit
    public static void exit() {
        MultiCoreEngine.get().chunkPacer().endChunkMapUpdate();
    }
}
