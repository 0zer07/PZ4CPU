package com.pz4cpu.config;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Properties;

/**
 * Hardware-adaptive, user-configurable settings for the PZ4CPU Multi-Core Engine.
 * Persisted to {@code %USERPROFILE%/Zomboid/pz4cpu.properties} (or working directory fallback).
 * Defaults are conservative and stability-first on any CPU topology.
 */
public final class EngineConfig {

    public enum PerformanceMode {
        CONSERVATIVE,
        BALANCED,
        AGGRESSIVE
    }

    private volatile boolean enabled = true;
    private volatile int workerThreads = 0; // 0 = auto-adaptive based on hardware
    private volatile double maxCpuUtilizationTarget = 0.75;
    private volatile PerformanceMode performanceMode = PerformanceMode.BALANCED;
    private volatile boolean debugMode = false;

    // Individual feature toggles (all independently disableable for safety/debugging)
    private volatile boolean parallelAnimation = true;
    private volatile boolean parallelSeparation = true;
    private volatile boolean fastContactResolver = true;
    private volatile boolean parallelModelLights = true;
    private volatile boolean parallelBucketClassification = true;
    private volatile boolean chunkStreamPacer = true;
    private volatile double chunkBudgetBaseMs = 3.0;
    private volatile double chunkBudgetMaxMs = 8.0;
    private volatile boolean smartAdjacencyCache = true;
    private volatile boolean smartLosCache = true;
    private volatile boolean frameDistanceCache = true;

    // Dynamic scheduler thresholds (items required before fanning out to workers)
    private volatile int minAnimationBatchSize = 8;
    private volatile int minSeparationBatchSize = 16;
    private volatile int minModelLightBatchSize = 12;
    private volatile int minBucketBatchSize = 48;

    // Telemetry & HUD
    private volatile boolean telemetryEnabled = true;
    private volatile boolean telemetryHudVisible = false;
    private volatile int telemetryLogIntervalSeconds = 0; // 0 = disabled unless toggled

    private final File configFile;
    private long lastLoadedModified = -1L;

    public EngineConfig() {
        this(resolveDefaultConfigFile());
    }

    public EngineConfig(File configFile) {
        this.configFile = configFile;
        loadOrCreate();
    }

    private static File resolveDefaultConfigFile() {
        String custom = System.getProperty("pz4cpu.config");
        if (custom != null && !custom.isBlank()) {
            return new File(custom);
        }
        String userHome = System.getProperty("user.home", ".");
        File zomboidDir = new File(userHome, "Zomboid");
        if (zomboidDir.exists() && zomboidDir.isDirectory()) {
            return new File(zomboidDir, "pz4cpu.properties");
        }
        return new File("pz4cpu.properties");
    }

    /**
     * Computes a safe, hardware-adaptive worker thread count when {@code workerThreads == 0}.
     * Leaves headroom for MainThread, RenderThread, LightingThread, PathfindNativeThread, Audio, and OS.
     *
     * Examples:
     * - 4 logical CPUs  -> 2 workers (3 cores active incl. MainThread)
     * - 6 logical CPUs  -> 3 workers
     * - 8 logical CPUs  -> 4 workers
     * - 12 logical CPUs (Ryzen 5 5500, 6C/12T) -> 4 workers (Balanced), 3 (Conservative), 6 (Aggressive)
     * - 16 logical CPUs -> 6 workers (Balanced)
     */
    public int resolveWorkerCount() {
        int logicalCpus = Math.max(1, Runtime.getRuntime().availableProcessors());
        int hardMax = Math.max(1, logicalCpus - 2);
        if (workerThreads > 0) {
            return Math.min(workerThreads, hardMax);
        }

        // Approximate physical cores conservatively (most modern x86 CPUs are 2-way SMT)
        int estPhysical = logicalCpus >= 4 ? Math.max(2, logicalCpus / 2) : logicalCpus;
        int computed;
        switch (performanceMode) {
            case CONSERVATIVE -> computed = Math.max(2, Math.min(4, estPhysical - 2));
            case AGGRESSIVE -> computed = Math.max(2, Math.min(10, (int) Math.round(logicalCpus * 0.55)));
            case BALANCED -> {
                // On 6C/12T Ryzen 5 5500 -> 4 dedicated workers (+ MainThread + RenderThread = 6 cores engaged cleanly)
                computed = Math.max(2, Math.min(8, estPhysical - 1));
                if (logicalCpus >= 10 && computed < 4) {
                    computed = 4;
                }
            }
            default -> computed = Math.max(2, Math.min(6, estPhysical - 1));
        }

        // Respect CPU utilization target cap
        int utilCap = Math.max(1, (int) Math.floor(logicalCpus * clamp(maxCpuUtilizationTarget, 0.25, 0.95)) - 2);
        return Math.max(1, Math.min(Math.min(computed, utilCap), hardMax));
    }

    public synchronized void loadOrCreate() {
        if (configFile == null) {
            return;
        }
        if (!configFile.exists()) {
            save();
            return;
        }
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream(configFile)) {
            p.load(in);
            applyProperties(p);
            lastLoadedModified = configFile.lastModified();
        } catch (IOException ignored) {
            // Keep safe defaults
        }
    }

    public synchronized boolean reloadIfModified() {
        if (configFile == null || !configFile.exists()) {
            return false;
        }
        long mod = configFile.lastModified();
        if (mod > lastLoadedModified) {
            loadOrCreate();
            return true;
        }
        return false;
    }

    public synchronized void save() {
        if (configFile == null) {
            return;
        }
        Properties p = toProperties();
        File parent = configFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try (FileOutputStream out = new FileOutputStream(configFile)) {
            p.store(out, "PZ4CPU Multi-Core Performance Engine Configuration (Build 42)");
            lastLoadedModified = configFile.lastModified();
        } catch (IOException ignored) {
        }
    }

    private void applyProperties(Properties p) {
        enabled = parseBool(p, "enabled", enabled);
        workerThreads = parseInt(p, "workerThreads", workerThreads, 0, 32);
        maxCpuUtilizationTarget = parseDouble(p, "maxCpuUtilizationTarget", maxCpuUtilizationTarget, 0.25, 0.95);
        performanceMode = parseMode(p.getProperty("performanceMode"), performanceMode);
        debugMode = parseBool(p, "debugMode", debugMode);

        parallelAnimation = parseBool(p, "feature.parallelAnimation", parallelAnimation);
        parallelSeparation = parseBool(p, "feature.parallelSeparation", parallelSeparation);
        fastContactResolver = parseBool(p, "feature.fastContactResolver", fastContactResolver);
        parallelModelLights = parseBool(p, "feature.parallelModelLights", parallelModelLights);
        parallelBucketClassification = parseBool(p, "feature.parallelBucketClassification", parallelBucketClassification);
        chunkStreamPacer = parseBool(p, "feature.chunkStreamPacer", chunkStreamPacer);
        chunkBudgetBaseMs = parseDouble(p, "chunk.budgetBaseMs", chunkBudgetBaseMs, 0.5, 20.0);
        chunkBudgetMaxMs = parseDouble(p, "chunk.budgetMaxMs", chunkBudgetMaxMs, 1.0, 40.0);
        smartAdjacencyCache = parseBool(p, "feature.smartAdjacencyCache", smartAdjacencyCache);
        smartLosCache = parseBool(p, "feature.smartLosCache", smartLosCache);
        frameDistanceCache = parseBool(p, "feature.frameDistanceCache", frameDistanceCache);

        minAnimationBatchSize = parseInt(p, "scheduler.minAnimationBatchSize", minAnimationBatchSize, 4, 512);
        minSeparationBatchSize = parseInt(p, "scheduler.minSeparationBatchSize", minSeparationBatchSize, 4, 512);
        minModelLightBatchSize = parseInt(p, "scheduler.minModelLightBatchSize", minModelLightBatchSize, 4, 512);
        minBucketBatchSize = parseInt(p, "scheduler.minBucketBatchSize", minBucketBatchSize, 8, 1024);

        telemetryEnabled = parseBool(p, "telemetry.enabled", telemetryEnabled);
        telemetryHudVisible = parseBool(p, "telemetry.hudVisible", telemetryHudVisible);
        telemetryLogIntervalSeconds = parseInt(p, "telemetry.logIntervalSeconds", telemetryLogIntervalSeconds, 0, 3600);
    }

    private Properties toProperties() {
        Properties p = new Properties();
        p.setProperty("enabled", Boolean.toString(enabled));
        p.setProperty("workerThreads", Integer.toString(workerThreads));
        p.setProperty("maxCpuUtilizationTarget", Double.toString(maxCpuUtilizationTarget));
        p.setProperty("performanceMode", performanceMode.name());
        p.setProperty("debugMode", Boolean.toString(debugMode));

        p.setProperty("feature.parallelAnimation", Boolean.toString(parallelAnimation));
        p.setProperty("feature.parallelSeparation", Boolean.toString(parallelSeparation));
        p.setProperty("feature.fastContactResolver", Boolean.toString(fastContactResolver));
        p.setProperty("feature.parallelModelLights", Boolean.toString(parallelModelLights));
        p.setProperty("feature.parallelBucketClassification", Boolean.toString(parallelBucketClassification));
        p.setProperty("feature.chunkStreamPacer", Boolean.toString(chunkStreamPacer));
        p.setProperty("chunk.budgetBaseMs", Double.toString(chunkBudgetBaseMs));
        p.setProperty("chunk.budgetMaxMs", Double.toString(chunkBudgetMaxMs));
        p.setProperty("feature.smartAdjacencyCache", Boolean.toString(smartAdjacencyCache));
        p.setProperty("feature.smartLosCache", Boolean.toString(smartLosCache));
        p.setProperty("feature.frameDistanceCache", Boolean.toString(frameDistanceCache));

        p.setProperty("scheduler.minAnimationBatchSize", Integer.toString(minAnimationBatchSize));
        p.setProperty("scheduler.minSeparationBatchSize", Integer.toString(minSeparationBatchSize));
        p.setProperty("scheduler.minModelLightBatchSize", Integer.toString(minModelLightBatchSize));
        p.setProperty("scheduler.minBucketBatchSize", Integer.toString(minBucketBatchSize));

        p.setProperty("telemetry.enabled", Boolean.toString(telemetryEnabled));
        p.setProperty("telemetry.hudVisible", Boolean.toString(telemetryHudVisible));
        p.setProperty("telemetry.logIntervalSeconds", Integer.toString(telemetryLogIntervalSeconds));
        return p;
    }

    private static boolean parseBool(Properties p, String k, boolean def) {
        String v = p.getProperty(k);
        return v == null ? def : Boolean.parseBoolean(v.trim());
    }

    private static int parseInt(Properties p, String k, int def, int min, int max) {
        String v = p.getProperty(k);
        if (v == null) return def;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(v.trim())));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static double parseDouble(Properties p, String k, double def, double min, double max) {
        String v = p.getProperty(k);
        if (v == null) return def;
        try {
            return clamp(Double.parseDouble(v.trim()), min, max);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static PerformanceMode parseMode(String v, PerformanceMode def) {
        if (v == null) return def;
        try {
            return PerformanceMode.valueOf(v.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return def;
        }
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    // Getters & Setters
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getWorkerThreads() { return workerThreads; }
    public void setWorkerThreads(int workerThreads) { this.workerThreads = Math.max(0, Math.min(32, workerThreads)); }
    public double getMaxCpuUtilizationTarget() { return maxCpuUtilizationTarget; }
    public void setMaxCpuUtilizationTarget(double target) { this.maxCpuUtilizationTarget = clamp(target, 0.25, 0.95); }
    public PerformanceMode getPerformanceMode() { return performanceMode; }
    public void setPerformanceMode(PerformanceMode mode) { if (mode != null) this.performanceMode = mode; }
    public boolean isDebugMode() { return debugMode; }
    public void setDebugMode(boolean debugMode) { this.debugMode = debugMode; }

    public boolean isParallelAnimation() { return enabled && parallelAnimation; }
    public void setParallelAnimation(boolean v) { this.parallelAnimation = v; }
    public boolean isParallelSeparation() { return enabled && parallelSeparation; }
    public void setParallelSeparation(boolean v) { this.parallelSeparation = v; }
    public boolean isFastContactResolver() { return enabled && fastContactResolver; }
    public void setFastContactResolver(boolean v) { this.fastContactResolver = v; }
    public boolean isParallelModelLights() { return enabled && parallelModelLights; }
    public void setParallelModelLights(boolean v) { this.parallelModelLights = v; }
    public boolean isParallelBucketClassification() { return enabled && parallelBucketClassification; }
    public void setParallelBucketClassification(boolean v) { this.parallelBucketClassification = v; }
    public boolean isChunkStreamPacer() { return enabled && chunkStreamPacer; }
    public void setChunkStreamPacer(boolean v) { this.chunkStreamPacer = v; }
    public double getChunkBudgetBaseMs() { return chunkBudgetBaseMs; }
    public void setChunkBudgetBaseMs(double ms) { this.chunkBudgetBaseMs = clamp(ms, 0.5, 20.0); }
    public double getChunkBudgetMaxMs() { return chunkBudgetMaxMs; }
    public void setChunkBudgetMaxMs(double ms) { this.chunkBudgetMaxMs = clamp(ms, 1.0, 40.0); }
    public boolean isSmartAdjacencyCache() { return enabled && smartAdjacencyCache; }
    public void setSmartAdjacencyCache(boolean v) { this.smartAdjacencyCache = v; }
    public boolean isSmartLosCache() { return enabled && smartLosCache; }
    public void setSmartLosCache(boolean v) { this.smartLosCache = v; }
    public boolean isFrameDistanceCache() { return enabled && frameDistanceCache; }
    public void setFrameDistanceCache(boolean v) { this.frameDistanceCache = v; }

    public int getMinAnimationBatchSize() { return minAnimationBatchSize; }
    public int getMinSeparationBatchSize() { return minSeparationBatchSize; }
    public int getMinModelLightBatchSize() { return minModelLightBatchSize; }
    public int getMinBucketBatchSize() { return minBucketBatchSize; }

    public boolean isTelemetryEnabled() { return telemetryEnabled; }
    public void setTelemetryEnabled(boolean v) { this.telemetryEnabled = v; }
    public boolean isTelemetryHudVisible() { return telemetryHudVisible; }
    public void setTelemetryHudVisible(boolean v) { this.telemetryHudVisible = v; }
    public int getTelemetryLogIntervalSeconds() { return telemetryLogIntervalSeconds; }
    public void setTelemetryLogIntervalSeconds(int sec) { this.telemetryLogIntervalSeconds = Math.max(0, sec); }
    public File getConfigFile() { return configFile; }
}
