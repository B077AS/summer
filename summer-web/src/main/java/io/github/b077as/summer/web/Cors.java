package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Status;

/** Cross-origin access, closed unless {@code web.cors.origins} names who may. */
final class Cors {
    private Cors() { }

    /** Adds the response headers. True if the request was a preflight and is now answered. */
    static boolean handle(WebOptions options, Exchange exchange) {
        if (options.origins().isEmpty()) return false;
        var request = exchange.request();
        var response = exchange.response();
        response.header("Vary", "Origin");
        String origin = request.headers().first("Origin");
        if (origin == null) return false;
        boolean any = options.origins().contains("*");
        boolean allowed = any || options.origins().contains(origin);
        boolean preflight = request.method() == Method.OPTIONS && request.headers().first("Access-Control-Request-Method") != null;
        if (allowed) {
            response.setHeader("Access-Control-Allow-Origin", any ? "*" : origin);
            if (options.credentials()) response.setHeader("Access-Control-Allow-Credentials", "true");
        }
        if (!preflight) return false;
        if (allowed) {
            response.setHeader("Access-Control-Allow-Methods", options.corsMethods());
            response.setHeader("Access-Control-Allow-Headers", options.corsHeaders());
            response.setHeader("Access-Control-Max-Age", Long.toString(options.corsMaxAge()));
        }
        response.status(allowed ? Status.NO_CONTENT : Status.FORBIDDEN);
        return true;
    }
}
