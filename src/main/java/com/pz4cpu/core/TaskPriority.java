package com.pz4cpu.core;

/**
 * Execution priority tiers for the Dynamic Task Scheduler.
 */
public enum TaskPriority {
    /** Frame-critical barrier work required before render/commit (e.g. skeletal animation, horde separation). */
    CRITICAL(0),
    /** High-priority per-frame render prep (e.g. model light blending, bucket classification). */
    HIGH(1),
    /** Standard asynchronous world analysis / spatial preparation. */
    NORMAL(2),
    /** Opportunistic background cache warmup or telemetry aggregation. */
    LOW(3);

    public final int rank;

    TaskPriority(int rank) {
        this.rank = rank;
    }
}
