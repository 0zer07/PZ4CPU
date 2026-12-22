package com.pz4cpu.core;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Bounded lock-free producer-consumer queue for safely transferring worker-computed results
 * back to the Main Game Thread for deterministic application.
 */
public final class ResultQueue<T> {
    private final ConcurrentLinkedQueue<T> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger approxSize = new AtomicInteger(0);
    private final int maxCapacity;

    public ResultQueue(int maxCapacity) {
        this.maxCapacity = Math.max(16, maxCapacity);
    }

    public boolean offer(T item) {
        if (item == null) return false;
        if (approxSize.get() >= maxCapacity) {
            return false;
        }
        queue.offer(item);
        approxSize.incrementAndGet();
        return true;
    }

    /**
     * Drains up to {@code maxItems} completed results on the owning Main Thread.
     */
    public int drainOnMainThread(Consumer<T> consumer, int maxItems) {
        int drained = 0;
        while (drained < maxItems) {
            T item = queue.poll();
            if (item == null) break;
            approxSize.decrementAndGet();
            consumer.accept(item);
            drained++;
        }
        return drained;
    }

    public int drainAll(Consumer<T> consumer) {
        return drainOnMainThread(consumer, Integer.MAX_VALUE);
    }

    public int size() {
        return Math.max(0, approxSize.get());
    }

    public void clear() {
        while (queue.poll() != null) {
            approxSize.decrementAndGet();
        }
        approxSize.set(0);
    }
}
