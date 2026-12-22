package com.pz4cpu.core;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Priority-ordered, deadline-aware task descriptor submitted to {@link WorkerPool}'s async priority queue.
 */
public final class ScheduledTask implements Comparable<ScheduledTask> {
    public final long sequence;
    public final String name;
    public final TaskPriority priority;
    public final long enqueueNanos;
    public final long deadlineNanos; // 0 = no deadline
    public final Runnable work;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    public ScheduledTask(long sequence, String name, TaskPriority priority, long deadlineNanos, Runnable work) {
        this.sequence = sequence;
        this.name = name;
        this.priority = priority;
        this.enqueueNanos = System.nanoTime();
        this.deadlineNanos = deadlineNanos;
        this.work = work;
    }

    public boolean cancel() {
        return cancelled.compareAndSet(false, true);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public boolean isExpired(long nowNanos) {
        return deadlineNanos > 0L && nowNanos > deadlineNanos;
    }

    @Override
    public int compareTo(ScheduledTask other) {
        int cmp = Integer.compare(this.priority.rank, other.priority.rank);
        if (cmp != 0) return cmp;
        return Long.compare(this.sequence, other.sequence);
    }
}
