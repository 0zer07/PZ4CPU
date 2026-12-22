package com.pz4cpu;

import com.pz4cpu.config.EngineConfig;
import com.pz4cpu.core.MultiCoreEngine;
import com.pz4cpu.core.ThreadSafetyGuard;
import com.pz4cpu.telemetry.PerformanceMonitor;
import me.zed_0xff.zombie_buddy.Exposer;

/**
 * Lua API exposed automatically by ZombieBuddy ({@code @Exposer.LuaClass}) as global {@code PZ4CPU}.
 * Drives the optional in-game Performance Monitor HUD (F9), Mod Options toggles, and live
 * CSV Benchmark Recorder (F10).
 */
@Exposer.LuaClass(name = "PZ4CPU")
public final class PZ4CPULuaApi {

    public static boolean isEnabled() {
        return MultiCoreEngine.get().config().isEnabled();
    }

    public static void setEnabled(boolean enabled) {
        EngineConfig cfg = MultiCoreEngine.get().config();
        cfg.setEnabled(enabled);
        cfg.save();
    }

    public static int getWorkerCount() {
        return MultiCoreEngine.get().workerPool().getWorkerCount();
    }

    public static void setWorkerThreads(int count) {
        EngineConfig cfg = MultiCoreEngine.get().config();
        cfg.setWorkerThreads(count);
        cfg.save();
        MultiCoreEngine.get().applyRuntimeWorkerReconfig();
    }

    public static String getPerformanceMode() {
        return MultiCoreEngine.get().config().getPerformanceMode().name();
    }

    public static void setPerformanceMode(String mode) {
        try {
            EngineConfig cfg = MultiCoreEngine.get().config();
            cfg.setPerformanceMode(EngineConfig.PerformanceMode.valueOf(mode.toUpperCase()));
            cfg.save();
            MultiCoreEngine.get().applyRuntimeWorkerReconfig();
        } catch (IllegalArgumentException ignored) {
        }
    }

    public static boolean isHudVisible() {
        return MultiCoreEngine.get().config().isTelemetryHudVisible();
    }

    public static void setHudVisible(boolean visible) {
        EngineConfig cfg = MultiCoreEngine.get().config();
        cfg.setTelemetryHudVisible(visible);
        cfg.save();
    }

    public static boolean toggleHud() {
        boolean next = !isHudVisible();
        setHudVisible(next);
        return next;
    }

    // Individual feature toggles for Mod Options & safe debugging
    public static boolean isParallelAnimation() { return MultiCoreEngine.get().config().isParallelAnimation(); }
    public static void setParallelAnimation(boolean v) { MultiCoreEngine.get().config().setParallelAnimation(v); MultiCoreEngine.get().config().save(); }

    public static boolean isParallelSeparation() { return MultiCoreEngine.get().config().isParallelSeparation(); }
    public static void setParallelSeparation(boolean v) { MultiCoreEngine.get().config().setParallelSeparation(v); MultiCoreEngine.get().config().save(); }

    public static boolean isFastContactResolver() { return MultiCoreEngine.get().config().isFastContactResolver(); }
    public static void setFastContactResolver(boolean v) { MultiCoreEngine.get().config().setFastContactResolver(v); MultiCoreEngine.get().config().save(); }

    public static boolean isParallelModelLights() { return MultiCoreEngine.get().config().isParallelModelLights(); }
    public static void setParallelModelLights(boolean v) { MultiCoreEngine.get().config().setParallelModelLights(v); MultiCoreEngine.get().config().save(); }

    public static boolean isParallelBuckets() { return MultiCoreEngine.get().config().isParallelBucketClassification(); }
    public static void setParallelBuckets(boolean v) { MultiCoreEngine.get().config().setParallelBucketClassification(v); MultiCoreEngine.get().config().save(); }

    public static boolean isChunkStreamPacer() { return MultiCoreEngine.get().config().isChunkStreamPacer(); }
    public static void setChunkStreamPacer(boolean v) { MultiCoreEngine.get().config().setChunkStreamPacer(v); MultiCoreEngine.get().config().save(); }

    public static boolean isSmartCaches() { return MultiCoreEngine.get().config().isSmartAdjacencyCache() || MultiCoreEngine.get().config().isSmartLosCache(); }
    public static void setSmartCaches(boolean v) {
        EngineConfig c = MultiCoreEngine.get().config();
        c.setSmartAdjacencyCache(v);
        c.setSmartLosCache(v);
        c.setFrameDistanceCache(v);
        c.save();
    }

    // Telemetry getters for Lua HUD
    public static String getDashboardText() {
        return MultiCoreEngine.get().monitor().formatDashboard();
    }

    public static double getFps() { return MultiCoreEngine.get().monitor().getLatestSnapshot().fps; }
    public static double getOnePercentLowFps() { return MultiCoreEngine.get().monitor().getLatestSnapshot().onePercentLowFps; }
    public static double getAvgFrameMs() { return MultiCoreEngine.get().monitor().getLatestSnapshot().avgFrameMs; }
    public static double getMainThreadMs() { return MultiCoreEngine.get().monitor().getLatestSnapshot().mainThreadMs; }
    public static double getMainThreadCpuPct() { return MultiCoreEngine.get().monitor().getLatestSnapshot().mainThreadCpuPct; }
    public static double getCacheHitRatePct() { return MultiCoreEngine.get().monitor().getLatestSnapshot().cacheHitRatePct; }
    public static int getSpikeCount() { return MultiCoreEngine.get().monitor().getLatestSnapshot().spikeCount; }

    public static double getWorkerCpuPct(int zeroBasedIndex) {
        PerformanceMonitor.Snapshot s = MultiCoreEngine.get().monitor().getLatestSnapshot();
        if (zeroBasedIndex < 0 || zeroBasedIndex >= s.workerCpuPct.length) return 0.0;
        return s.workerCpuPct[zeroBasedIndex];
    }

    // Live CSV Benchmark Controls (F10)
    public static boolean isBenchmarkRecording() {
        return MultiCoreEngine.get().benchmarkRecorder().isRecording();
    }

    public static boolean toggleBenchmark(String label) {
        MultiCoreEngine eng = MultiCoreEngine.get();
        if (eng.benchmarkRecorder().isRecording()) {
            eng.benchmarkRecorder().stop();
            return false;
        }
        return eng.benchmarkRecorder().start(label, eng.workerPool().getWorkerCount(), eng.config().isEnabled());
    }

    public static String getHealthSummary() {
        ThreadSafetyGuard g = MultiCoreEngine.get().guard();
        StringBuilder sb = new StringBuilder();
        for (ThreadSafetyGuard.Feature f : ThreadSafetyGuard.Feature.values()) {
            if (!g.isFeatureHealthy(f)) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(f.label).append("=TRIPPED(").append(g.getTripReason(f)).append(")");
            }
        }
        return sb.length() == 0 ? "ALL HEALTHY" : sb.toString();
    }
}
