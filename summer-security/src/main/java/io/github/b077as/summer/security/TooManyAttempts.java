package io.github.b077as.summer.security;

import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.HttpError;

import java.util.Map;

/** 429: too many failed logins, or past a {@link RateLimiter}. */
public class TooManyAttempts extends HttpError {
    private static final long serialVersionUID = 1L;

    private final long retrySeconds;

    TooManyAttempts(long retrySeconds) { this(retrySeconds, "too many failed logins, try again later"); }

    TooManyAttempts(long retrySeconds, String detail) {
        super(Status.TOO_MANY_REQUESTS, detail);
        this.retrySeconds = retrySeconds;
    }

    public long retrySeconds() { return retrySeconds; }

    @Override public Map<String, String> headers() { return Map.of("Retry-After", Long.toString(retrySeconds)); }
}
