package io.github.b077as.summer.security;

import java.time.Duration;

/**
 * Limits how often something happens, such as sign-ups or password-reset mails. Every application with security has one;
 * take it as a constructor parameter. For a route, {@link Limit} is shorter.
 *
 * <pre>{@code limits.check("register:" + client.address(), 10, Duration.ofHours(1)); }</pre>
 *
 * A key has {@code max} at once, refilled evenly over {@code window}. Logins have their own limits and need nothing. Counts are per instance unless {@code security.store} is
 * {@code database} or {@code redis}.
 */
public interface RateLimiter {
    /**
     * Counts one more of {@code key}. After {@code max} at once, the next is allowed {@code window / max} later.
     *
     * @throws TooManyAttempts (429) when none is left
     */
    void check(String key, int max, Duration window);

    /** The nanoseconds it takes one call to be given back; for implementations. */
    static long interval(int max, Duration window) {
        if (max < 1 || window.isNegative() || window.compareTo(Duration.ofDays(3650)) > 0 || window.toNanos() / max < 1000) {
            throw new IllegalArgumentException("a limit is at least 1 in a positive time, and at most one a microsecond");
        }
        return window.toNanos() / max;
    }
}
