package io.github.b077as.summer.starter;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * {@code @Use(ServerModule.class)} on the application gives it an HTTP server that serves the application's
 * {@link io.github.b077as.summer.http.Handler} component, configured by the {@code server.*} properties.
 */
@Module
@Use({LogBridge.class, WebServer.class, RequestLog.class, ServerSettings.class})
public class ServerModule {
    private ServerModule() { }
}
