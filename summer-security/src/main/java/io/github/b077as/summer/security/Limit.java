package io.github.b077as.summer.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * How often a route may be called: {@code value} times at once, refilled evenly over {@code per}. Over it the answer is 429
 * with {@code Retry-After}.
 *
 * <pre>{@code @Post("/register") @Public @Limit(value = 10, per = "1h") void register(SignUp form) }</pre>
 *
 * A route that needs a login is counted per user, an open one per client address (IPv6 by its /64); behind a proxy that
 * needs {@code web.forwarded.trusted}. On a {@code @Controller} it is the default of each route, counted separately. On a
 * {@code @Socket} it limits opening, on a {@code @Topic} messages. For a key of your own use {@link RateLimiter}.
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.CLASS)
@Documented
public @interface Limit {
    int value();

    /** A duration such as {@code 10s}, {@code 1m} or {@code 1h}. */
    String per();
}
