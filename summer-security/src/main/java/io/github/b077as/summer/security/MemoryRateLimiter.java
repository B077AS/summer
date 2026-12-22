package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.When;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * A token bucket per key in memory, one number each. Past 100,000 keys those nearest to a full bucket are forgotten first,
 * so a flood of new keys does not release a caller who is being refused.
 */
@Component
@When(missing = RateLimiter.class)
public class MemoryRateLimiter implements RateLimiter {
    private static final int LIMIT = 100_000;

    /** For each key the time its bucket is full again, in nanoseconds since {@link #start}. */
    private final ConcurrentHashMap<String, Long> full = new ConcurrentHashMap<>();
    private final AtomicBoolean sweeping = new AtomicBoolean();
    private final LongSupplier clock;
    private final long start;
    private final int limit;

    public MemoryRateLimiter() { this(System::nanoTime, LIMIT); }

    /** With a clock and a size a test chooses. */
    static MemoryRateLimiter timed(LongSupplier clock, int limit) { return new MemoryRateLimiter(clock, limit); }

    private MemoryRateLimiter(LongSupplier clock, int limit) {
        this.clock = clock;
        this.start = clock.getAsLong();
        this.limit = limit;
    }

    @Override public void check(String key, int max, Duration window) {
        long interval = RateLimiter.interval(max, window);
        long burst = interval * max;
        long now = clock.getAsLong() - start;
        long[] wait = new long[1];
        full.compute(key, (k, before) -> {
            long from = before == null ? now : Math.max(before, now);
            if (from - now <= burst - interval) return from + interval;
            wait[0] = from - now - (burst - interval);
            return before;
        });
        if (wait[0] > 0) throw new TooManyAttempts((wait[0] + 999_999_999) / 1_000_000_000, "too many requests, try again later");
        if (full.size() > limit && sweeping.compareAndSet(false, true)) {
            try {
                sweep(now);
            } finally {
                sweeping.set(false);
            }
        }
    }

    /** Full buckets hold nothing worth keeping; if that is not enough, the fullest go until a tenth is free. */
    private void sweep(long now) {
        full.values().removeIf(at -> at <= now);
        int spare = full.size() - (limit - limit / 10);
        if (spare <= 0) return;
        long[] times = full.values().stream().mapToLong(Long::longValue).toArray();
        Arrays.sort(times);
        long last = times[Math.min(spare, times.length) - 1];
        full.values().removeIf(at -> at <= last);
    }

    int size() { return full.size(); }
}
