package io.github.b077as.summer.security;

import java.time.Duration;

/**
 * Limits how often something happens, such as sign-ups or password-reset mails. Every application with security has one;
 * take it as a constructor parameter.
 *
 * <pre>{@code limits.check("register:" + client.address(), 10, Duration.ofHours(1)); }</pre>
 *
 * Logins have their own limits and need nothing. Counts are per instance unless {@link JdbcStores} is used.
 */
public interface RateLimiter {
    /**
     * Counts one more of {@code key}.
     *
     * @throws TooManyAttempts (429) when {@code max} have been counted within {@code window}
     */
    void check(String key, int max, Duration window);
}
