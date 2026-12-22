package io.github.b077as.summer.client;

/** Which HTTP to speak. */
public enum Version {
    /**
     * HTTP/2 where the server offers it over TLS, HTTP/1.1 otherwise. Without TLS a transport speaks HTTP/1.1, or asks to
     * upgrade as the JDK's does.
     */
    AUTO,
    HTTP_1_1,
    /** Insist on HTTP/2; without TLS that means "prior knowledge", which the JDK's client cannot do. */
    HTTP_2
}
