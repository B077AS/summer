package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Order;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.web.Filter;

/**
 * Headers that are right for nearly every site, set before the route runs so that a route can replace one. No content
 * security policy beyond framing: a useful one depends on the pages. {@code security.headers=false} turns this off.
 */
@Component
@Order(-1000)
public class SecurityHeaders implements Filter {
    private final boolean enabled;

    public SecurityHeaders(@Config("security.headers") @Default("true") boolean enabled) {
        this.enabled = enabled;
    }

    @Override public void filter(Exchange exchange, Next next) throws Exception {
        if (enabled) {
            Response response = exchange.response();
            response.setHeader("X-Content-Type-Options", "nosniff")
                    .setHeader("X-Frame-Options", "DENY")
                    .setHeader("Content-Security-Policy", "frame-ancestors 'none'")
                    .setHeader("Referrer-Policy", "strict-origin-when-cross-origin")
                    .setHeader("Cross-Origin-Opener-Policy", "same-origin");
            if (exchange.request().isSecure()) response.setHeader("Strict-Transport-Security", "max-age=31536000");
            var headers = exchange.request().headers();
            // an answer meant for one person must not be kept by a shared cache
            if (headers.first("Authorization") != null || headers.first("Cookie") != null) response.setHeader("Cache-Control", "no-store");
        }
        next.proceed();
    }
}
