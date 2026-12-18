package com.tagokoder.account.infra.security.grpc;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** Per-process, per-verified-customer sliding window; no account numbers stored. */
public final class RecipientLookupLimiter {
    private static final long WINDOW = Duration.ofMinutes(1).toNanos();
    private static final int LIMIT = 10;
    private static final int MAX_CUSTOMERS = 10_000;
    private final Map<String, java.util.ArrayDeque<Long>> attempts = new HashMap<>();

    public synchronized boolean tryAcquire(String customerId) {
        long now = System.nanoTime();
        attempts.entrySet().removeIf(e -> {
            var queue = e.getValue();
            while (!queue.isEmpty() && now - queue.peekFirst() >= WINDOW) queue.removeFirst();
            return queue.isEmpty();
        });
        var queue = attempts.get(customerId);
        if (queue == null) {
            if (attempts.size() >= MAX_CUSTOMERS) return false;
            queue = new java.util.ArrayDeque<>();
            attempts.put(customerId, queue);
        }
        if (queue.size() >= LIMIT) return false;
        queue.addLast(now);
        return true;
    }
}
