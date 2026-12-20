package io.github.b077as.summer.http;

/**
 * Application entry point of the engine. Runs on a virtual thread by default, so blocking calls (JDBC, files, HTTP clients)
 * are fine. An exception becomes a generic {@code 500} (details are logged, never sent).
 */
@FunctionalInterface
public interface Handler {
    void handle(Exchange exchange) throws Exception;
}
