package dev.belterr.bauth.core.security;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Limits how many password attempts a single key (an IP) can make within a time window. It is
 * checked before computing a hash, which is the expensive operation.
 */
public final class AttemptLimiter {

    private final int maxAttempts;
    private final long windowNanos;
    private final LongSupplier clock;
    private final Map<String, ArrayDeque<Long>> attempts = new ConcurrentHashMap<>();

    public AttemptLimiter(int maxAttempts, Duration window) {
        this(maxAttempts, window, System::nanoTime);
    }

    /** @param clock current time in nanoseconds */
    public AttemptLimiter(int maxAttempts, Duration window, LongSupplier clock) {
        this.maxAttempts = maxAttempts;
        this.windowNanos = window.toNanos();
        this.clock = clock;
    }

    /**
     * Records an attempt.
     *
     * @return {@code false} if the key has used up its attempts and this one must be rejected
     */
    public boolean tryAcquire(String key) {
        long now = clock.getAsLong();
        boolean[] allowed = new boolean[1];
        attempts.compute(key, (ignored, times) -> {
            ArrayDeque<Long> queue = times == null ? new ArrayDeque<>() : times;
            prune(queue, now);
            if (queue.size() < maxAttempts) {
                queue.addLast(now);
                allowed[0] = true;
            }
            return queue;
        });
        return allowed[0];
    }

    /** Removes keys without recent attempts. Should be called from time to time. */
    public void cleanUp() {
        long now = clock.getAsLong();
        for (String key : attempts.keySet()) {
            attempts.computeIfPresent(key, (ignored, queue) -> {
                prune(queue, now);
                return queue.isEmpty() ? null : queue;
            });
        }
    }

    private void prune(ArrayDeque<Long> queue, long now) {
        while (!queue.isEmpty() && now - queue.peekFirst() >= windowNanos) {
            queue.removeFirst();
        }
    }
}
