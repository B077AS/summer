package io.github.b077as.summer.http;

/** What a TLS-enabled server does with a plaintext request that arrives on the same port. */
public enum PlaintextPolicy {
    /** Serve it like any other request (useful for local development and health checks behind a proxy). */
    ALLOW,
    /** Answer {@code 308 Permanent Redirect} to the {@code https://} URL (the default: secure unless you say otherwise). */
    REDIRECT,
    /** Answer {@code 403} and close. */
    REJECT
}
