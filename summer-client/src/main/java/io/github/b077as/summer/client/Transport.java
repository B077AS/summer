package io.github.b077as.summer.client;

import io.github.b077as.summer.http.Headers;

import javax.net.ssl.SSLContext;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;

/**
 * What sends a request: implement it to plug another HTTP library into {@link Http}. Every transport must keep the same
 * promises: redirects are not followed, nothing is retried behind the caller's back, no cookies are kept, the whole call
 * ends within its timeout, and a body over {@code maxBytes} is an error.
 */
public interface Transport extends AutoCloseable {
    /** Makes transports. A component of this type is how an application chooses one, as with a JSON codec. */
    @FunctionalInterface
    interface Factory {
        Transport create(Settings settings);
    }

    /** @param trust what the server's certificate is checked against, with the context built from it; both null for the JDK's defaults */
    record Settings(Duration connectTimeout, Version version, SSLContext tls, X509TrustManager trust) { }

    /** @param body null when the request has none */
    record Sent(String method, URI uri, Headers headers, byte[] body, Duration timeout, int maxBytes) { }

    record Received(int status, Version version, Headers headers, byte[] body) { }

    Received exchange(Sent request) throws IOException, InterruptedException;

    @Override
    void close();
}
