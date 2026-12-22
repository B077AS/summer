package io.github.b077as.summer.security;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The token bucket, against a clock that moves only when told to. */
class MemoryRateLimiterTest {
    private static final Duration HOUR = Duration.ofHours(1);
    private final AtomicLong now = new AtomicLong(-5_000);   // nanoTime may be negative

    private void pass(long seconds) { now.addAndGet(Duration.ofSeconds(seconds).toNanos()); }

    private static void times(MemoryRateLimiter limits, String key, int count) {
        for (int i = 0; i < count; i++) limits.check(key, 10, HOUR);
    }

    @Test void theBurstThenOneEveryInterval() {
        var limits = MemoryRateLimiter.timed(now::get, 100);
        times(limits, "a", 10);
        var refused = assertThrows(TooManyAttempts.class, () -> limits.check("a", 10, HOUR));
        assertEquals(360, refused.retrySeconds());
        pass(359);
        assertEquals(1, assertThrows(TooManyAttempts.class, () -> limits.check("a", 10, HOUR)).retrySeconds());
        pass(1);
        limits.check("a", 10, HOUR);   // refused calls cost nothing: exactly one has come back
        assertThrows(TooManyAttempts.class, () -> limits.check("a", 10, HOUR));
        pass(3600);
        times(limits, "a", 10);
        assertThrows(TooManyAttempts.class, () -> limits.check("a", 10, HOUR));
        pass(36_000);
        times(limits, "a", 10);        // a long rest does not add up to more than one burst
        assertThrows(TooManyAttempts.class, () -> limits.check("a", 10, HOUR));
    }

    @Test void aFloodOfKeysDoesNotReleaseACallerWhoIsRefused() {
        var limits = MemoryRateLimiter.timed(now::get, 100);
        times(limits, "victim", 10);
        for (int i = 0; i < 10_000; i++) limits.check("flood" + i, 10, HOUR);
        assertTrue(limits.size() <= 101, "kept " + limits.size());
        assertThrows(TooManyAttempts.class, () -> limits.check("victim", 10, HOUR));
    }

    @Test void senselessLimitsAreRefused() {
        var limits = new MemoryRateLimiter();
        assertThrows(IllegalArgumentException.class, () -> limits.check("a", 0, HOUR));
        assertThrows(IllegalArgumentException.class, () -> limits.check("a", 1, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> limits.check("a", 1, Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> limits.check("a", 1001, Duration.ofMillis(1)));
        assertThrows(IllegalArgumentException.class, () -> limits.check("a", 1, Duration.ofDays(4000)));
        limits.check("a", 1000, Duration.ofMillis(1));
    }
}
