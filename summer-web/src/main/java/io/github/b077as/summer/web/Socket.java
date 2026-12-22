package io.github.b077as.summer.web;

import java.lang.annotation.*;

/**
 * A component that is a WebSocket endpoint: it implements {@code SocketHandler}, and the value is its path. Filters run
 * on the opening request as on any other, and the handler's {@code allowOrigin} decides which web pages may connect.
 */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Socket {
    String value();

    /** Which {@link Site} serves it; empty for the main one. */
    String site() default "";
}
