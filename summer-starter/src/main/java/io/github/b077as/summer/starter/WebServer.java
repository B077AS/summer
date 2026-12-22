package io.github.b077as.summer.starter;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.RequestScope;
import io.github.b077as.summer.core.Start;
import io.github.b077as.summer.core.Stop;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.HttpServer;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.ServerConfig;
import io.github.b077as.summer.http.ServerListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Consumer;

/** Runs the engine for the application's {@link Handler}. Every request runs inside its own {@link RequestScope}. */
@Component
public class WebServer {
    private static final Logger LOG = LoggerFactory.getLogger(WebServer.class);

    private final Optional<Handler> handler;
    private final ServerSettings settings;
    private final List<ServerListener> listeners;
    private final List<ServerCustomizer> customizers;
    private volatile HttpServer server;

    public WebServer(Optional<Handler> handler, ServerSettings settings, List<ServerListener> listeners, List<ServerCustomizer> customizers) {
        this.handler = handler;
        this.settings = settings;
        this.listeners = listeners;
        this.customizers = customizers;
    }

    @Start
    public void start() throws IOException {
        if (handler.isEmpty()) {
            LOG.warn("no Handler component: the HTTP server is not started");
            return;
        }
        if (!settings.enabled()) return;
        Handler target = handler.get();
        server = HttpServer.start(configuration(), exchange -> RequestScope.run(() -> target.handle(exchange)));
    }

    private ServerConfig configuration() {
        ServerConfig.Builder b = ServerConfig.builder().port(settings.port());
        settings.host().ifPresent(b::host);
        settings.loops().ifPresent(b::loops);
        settings.backlog().ifPresent(b::backlog);
        settings.maxConnections().ifPresent(b::maxConnections);
        settings.maxRequestLine().ifPresent(b::maxRequestLine);
        settings.maxHeaderBytes().ifPresent(b::maxHeaderBytes);
        settings.maxHeaderCount().ifPresent(b::maxHeaderCount);
        settings.maxBodyBytes().ifPresent(b::maxBodyBytes);
        settings.maxPipeline().ifPresent(b::maxPipeline);
        b.http2(settings.http2());
        settings.maxConcurrentStreams().ifPresent(b::maxConcurrentStreams);
        settings.maxMessageBytes().ifPresent(b::maxMessageBytes);
        settings.maxUnsentBytes().ifPresent(b::maxUnsentBytes);
        settings.headerTimeout().ifPresent(b::headerTimeout);
        settings.bodyTimeout().ifPresent(b::bodyTimeout);
        settings.idleTimeout().ifPresent(b::idleTimeout);
        settings.writeTimeout().ifPresent(b::writeTimeout);
        settings.shutdownGrace().ifPresent(b::shutdownGrace);
        if (!settings.trustedProxies().isEmpty()) b.proxyProtocol(settings.trustedProxies().toArray(String[]::new));
        settings.tls().ifPresent(tls -> b.tls(tls.toConfig()).plaintext(tls.plaintext()));
        if (!listeners.isEmpty()) b.listener(new Listeners(listeners));
        customizers.forEach(c -> c.customize(b));      // ServerCustomizer is also how a replacement Protocol is set
        return b.build();
    }

    /** The bound port, if the server is running (useful with {@code server.port=0}). */
    public OptionalInt port() {
        HttpServer s = server;
        return s == null ? OptionalInt.empty() : OptionalInt.of(s.port());
    }

    @Stop
    public void stop() {
        HttpServer s = server;
        if (s != null) s.close();
    }

    /** The engine takes one listener; a failing one must not silence the others. */
    private record Listeners(List<ServerListener> all) implements ServerListener {
        private void each(Consumer<ServerListener> call) {
            for (ServerListener l : all) {
                try {
                    call.accept(l);
                } catch (RuntimeException e) {
                    LOG.warn("a server listener failed", e);
                }
            }
        }

        @Override public void connectionOpened(SocketAddress remote) { each(l -> l.connectionOpened(remote)); }
        @Override public void connectionClosed(SocketAddress remote) { each(l -> l.connectionClosed(remote)); }
        @Override public void requestCompleted(Request request, int status, long nanos) { each(l -> l.requestCompleted(request, status, nanos)); }
        @Override public void requestRejected(SocketAddress remote, int status, String reason) { each(l -> l.requestRejected(remote, status, reason)); }
        @Override public void timedOut(SocketAddress remote, String phase) { each(l -> l.timedOut(remote, phase)); }
    }
}
