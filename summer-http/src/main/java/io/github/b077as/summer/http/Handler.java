package io.github.b077as.summer.http;

/**
 * Application entry point of the engine. Runs on a virtual thread by default, so blocking calls (JDBC, files, HTTP clients)
 * are fine. An exception becomes a generic {@code 500} (details are logged, never sent).
 */
@FunctionalInterface
public interface Handler {
    void handle(Exchange exchange) throws Exception;

    /**
     * The largest body this request may bring when it is over {@link ServerConfig.Builder#maxBodyBytes}. Such a request is
     * handled while its body still arrives: {@link Request#bodyStream()} waits for it, and only a small part is in memory at a
     * time. 0, the default, answers 413. Asked on a thread that reads for many connections, and only for requests that need it:
     * look at the path and the method, and do not block.
     *
     * @param head the request without its body
     */
    default long maxBodyBytes(Request head) { return 0; }
}
