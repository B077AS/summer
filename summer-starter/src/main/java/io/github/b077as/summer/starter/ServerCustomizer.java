package io.github.b077as.summer.starter;

import io.github.b077as.summer.http.ServerConfig;

/** A component of this type can change anything on the server configuration before the server starts. */
@FunctionalInterface
public interface ServerCustomizer {
    void customize(ServerConfig.Builder builder);
}
