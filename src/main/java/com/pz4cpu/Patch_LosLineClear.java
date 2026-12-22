package com.pz4cpu;

import com.pz4cpu.core.MultiCoreEngine;
import com.pz4cpu.core.ThreadSafetyGuard;
import me.zed_0xff.zombie_buddy.Patch;
import zombie.iso.IsoCell;
import zombie.iso.LosUtil;

/**
 * Hooks the 9-argument {@code zombie.iso.LosUtil.lineClear(IsoCell, int, int, int, int, int, int, boolean, int)}
 * with our frame-scoped {@code LosQueryCache} (automatically invalidated every frame and whenever
 * {@code LosUtil.cachecleared} triggers).
 *
 * The 8-argument overload delegates directly to this 9-argument method, so both benefit automatically.
 */
@Patch(className = "zombie.iso.LosUtil", methodName = "lineClear", warmUp = true, strictMatch = true)
public final class Patch_LosLineClear {

    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.Argument(0) IsoCell cell,
        @Patch.Argument(1) int x0,
        @Patch.Argument(2) int y0,
        @Patch.Argument(3) int z0,
        @Patch.Argument(4) int x1,
        @Patch.Argument(5) int y1,
        @Patch.Argument(6) int z1,
        @Patch.Argument(7) boolean bIgnoreDoors,
        @Patch.Argument(8) int rangeTillWindows,
        @Patch.Local("pz4cpuCached") LosUtil.TestResults cached
    ) {
        MultiCoreEngine eng = MultiCoreEngine.get();
        if (!eng.config().isSmartLosCache()
            || !eng.guard().isFeatureHealthy(ThreadSafetyGuard.Feature.LOS_CACHE)
            || !eng.guard().isMainThread()) {
            cached = null;
            return false;
        }
        LosUtil.TestResults hit = eng.caches().los().get(x0, y0, z0, x1, y1, z1, bIgnoreDoors, rangeTillWindows);
        if (hit != null) {
            cached = hit;
            return true;
        }
        cached = null;
        return false;
    }

    @Patch.OnExit
    public static void exit(
        @Patch.Argument(1) int x0,
        @Patch.Argument(2) int y0,
        @Patch.Argument(3) int z0,
        @Patch.Argument(4) int x1,
        @Patch.Argument(5) int y1,
        @Patch.Argument(6) int z1,
        @Patch.Argument(7) boolean bIgnoreDoors,
        @Patch.Argument(8) int rangeTillWindows,
        @Patch.Local("pz4cpuCached") LosUtil.TestResults cached,
        @Patch.Return(readOnly = false) LosUtil.TestResults result
    ) {
        if (cached != null) {
            result = cached;
            return;
        }
        MultiCoreEngine eng = MultiCoreEngine.get();
        if (result != null
            && eng.config().isSmartLosCache()
            && eng.guard().isFeatureHealthy(ThreadSafetyGuard.Feature.LOS_CACHE)
            && eng.guard().isMainThread()) {
            eng.caches().los().put(x0, y0, z0, x1, y1, z1, bIgnoreDoors, rangeTillWindows, result);
        }
    }
}
