package com.pz4cpu.telemetry;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Records live gameplay benchmark runs to repeatable CSV files in {@code %USERPROFILE%/Zomboid/pz4cpu-benchmarks/}
 * so users can compare Baseline (engine disabled) vs Multi-Core (engine enabled) under identical scenarios.
 */
public final class BenchmarkRecorder {

    private volatile boolean recording = false;
    private PrintWriter writer;
    private File currentFile;
    private long startMs;
    private long lastWriteMs;
    private int samplesWritten;

    public synchronized boolean start(String label, int workerCount, boolean engineEnabled) {
        if (recording) return false;
        File dir = resolveBenchmarkDir();
        if (!dir.exists()) dir.mkdirs();

        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        String safeLabel = label == null ? "session" : label.replaceAll("[^a-zA-Z0-9_-]", "_");
        currentFile = new File(dir, "pz4cpu_" + safeLabel + "_" + (engineEnabled ? "mc" + workerCount : "baseline") + "_" + ts + ".csv");

        try {
            writer = new PrintWriter(new FileWriter(currentFile, false));
            writer.println("elapsed_s,fps,one_pct_low_fps,avg_frame_ms,p99_frame_ms,max_frame_ms,spikes,main_ms,worker_cpu_ms,main_cpu_pct,workers_cpu_sum_pct,tasks_per_sec,cache_hit_pct,ram_mb,gc_count,gc_pause_ms,gc_conc_ms,chunk_ms,cell_ms,render_ms,other_ms,chunks_wait,anim_ms,sep_ms,light_ms,anim_batch,sep_batch,top_spike");
            writer.flush();
            startMs = System.currentTimeMillis();
            lastWriteMs = 0L;
            samplesWritten = 0;
            recording = true;
            System.out.println("[PZ4CPU] Benchmark recording started -> " + currentFile.getAbsolutePath());
            return true;
        } catch (IOException e) {
            System.err.println("[PZ4CPU] Failed to start benchmark recording: " + e);
            return false;
        }
    }

    public synchronized void tick(PerformanceMonitor.Snapshot s) {
        if (!recording || writer == null || s == null) return;
        long now = System.currentTimeMillis();
        if (now - lastWriteMs < 1000L) return;
        lastWriteMs = now;
        double elapsedSec = (now - startMs) / 1000.0;
        double workerSumPct = 0.0;
        for (double w : s.workerCpuPct) workerSumPct += w;

        String safeSpike = s.topSpikeHotspot != null ? s.topSpikeHotspot.replace(',', '_') : "none";
        writer.printf(Locale.US,
            "%.1f,%.2f,%.2f,%.3f,%.3f,%.3f,%d,%.3f,%.3f,%.2f,%.2f,%.1f,%.2f,%d,%d,%d,%d,%.3f,%.3f,%.3f,%.3f,%d,%.3f,%.3f,%.3f,%d,%d,%s%n",
            elapsedSec, s.fps, s.onePercentLowFps, s.avgFrameMs, s.p99FrameMs, s.maxFrameMs, s.spikeCount,
            s.mainThreadMs, s.workerCpuMsPerFrame, s.mainThreadCpuPct, workerSumPct,
            s.tasksPerSecond, s.cacheHitRatePct, s.usedRamMb, s.gcCountDelta, s.gcTimeMsDelta, s.gcConcurrentMsDelta,
            s.chunkMs, s.cellMs, s.renderMs, s.otherMs, s.chunksWaiting,
            s.animMs, s.sepMs, s.lightMs, s.lastAnimBatch, s.lastSepBatch, safeSpike
        );
        writer.flush();
        samplesWritten++;
    }

    public synchronized String stop() {
        if (!recording) return null;
        recording = false;
        if (writer != null) {
            writer.flush();
            writer.close();
            writer = null;
        }
        String path = currentFile != null ? currentFile.getAbsolutePath() : "";
        System.out.println("[PZ4CPU] Benchmark recording stopped (" + samplesWritten + " samples) -> " + path);
        return path;
    }

    public boolean isRecording() {
        return recording;
    }

    public int getSamplesWritten() {
        return samplesWritten;
    }

    private static File resolveBenchmarkDir() {
        File z = new File(System.getProperty("user.home", "."), "Zomboid");
        if (z.exists() && z.isDirectory()) {
            return new File(z, "pz4cpu-benchmarks");
        }
        return new File("pz4cpu-benchmarks");
    }
}
