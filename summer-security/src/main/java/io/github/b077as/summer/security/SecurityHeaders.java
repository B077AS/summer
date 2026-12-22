package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Order;
import io.github.b077as.summer.http.CidrSet;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.web.Client;
import io.github.b077as.summer.web.Filter;

import java.util.List;

/**
 * Headers that are right for nearly every site, set before the route runs so that a route can replace one. The content
 * security policy only forbids plugins, {@code <base>} and framing; which scripts may run depends on the pages, so add
 * {@code default-src} or {@code script-src} in {@code security.headers.csp}. HSTS includes subdomains: set
 * {@code security.headers.hsts} if some of yours are still plain HTTP. {@code security.headers=false} turns all of it off.
 */
@Component
@Order(-1000)
public class SecurityHeaders implements Filter {
    private final boolean enabled;

    private final String policy;
    private final String transport;
    private final CidrSet proxies;

    public SecurityHeaders(@Config("security.headers") @Default("true") boolean enabled,
                           @Config("security.headers.csp") @Default("object-src 'none'; base-uri 'none'; frame-ancestors 'none'") String policy,
                           @Config("security.headers.hsts") @Default("max-age=31536000; includeSubDomains") String transport,
                           @Config("web.forwarded.trusted") @Default("") List<String> proxies) {
        this.enabled = enabled;
        this.policy = policy;
        this.transport = transport;
        this.proxies = Web.proxies(proxies);
    }

    @Override public void filter(Exchange exchange, Next next) throws Exception {
        if (enabled) {
            Response response = exchange.response();
            response.setHeader("X-Content-Type-Options", "nosniff")
                    .setHeader("X-Frame-Options", "DENY")
                    .setHeader("Content-Security-Policy", policy)
                    .setHeader("Referrer-Policy", "strict-origin-when-cross-origin")
                    .setHeader("Cross-Origin-Opener-Policy", "same-origin");
            if (!transport.isEmpty() && Client.of(exchange.request(), proxies).secure()) response.setHeader("Strict-Transport-Security", transport);
            var headers = exchange.request().headers();
            // an answer meant for one person must not be kept by a shared cache
            if (headers.first("Authorization") != null || headers.first("Cookie") != null) response.setHeader("Cache-Control", "no-store");
        }
        next.proceed();
    }
}
