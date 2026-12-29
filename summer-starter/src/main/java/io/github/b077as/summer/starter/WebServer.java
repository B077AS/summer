package io.github.b077as.summer.starter;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.RequestScope;
import io.github.b077as.summer.core.Settings;
import io.github.b077as.summer.core.PostInit;
import io.github.b077as.summer.core.PreDispose;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.HttpServer;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.ServerConfig;
import io.github.b077as.summer.http.ServerListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.SocketAddress;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Runs the engine for the application's {@link Handler}. Every request runs inside its own {@link RequestScope}. */
@Component
public class WebServer {
    private static final Logger LOG = LoggerFactory.getLogger(WebServer.class);

    private final Optional<Handler> handler;
    private final ServerSettings settings;
    private final List<ServerListener> listeners;
    private final List<ServerCustomizer> customizers;
    private final Settings properties;
    private final List<String> proxies;
    private final Map<String, Handler> sites = new LinkedHashMap<>();
    private final Map<String, HttpServer> siteServers = new ConcurrentHashMap<>();
    private volatile HttpServer server;

    public WebServer(Optional<Handler> handler, ServerSettings settings, List<ServerListener> listeners, List<ServerCustomizer> customizers,
                     Settings properties, @Config("web.forwarded.trusted") @Default("") List<String> proxies) {
        this.proxies = proxies;
        this.properties = properties;
        this.handler = handler;
        this.settings = settings;
        this.listeners = listeners;
        this.customizers = customizers;
    }

    /** For the generated wiring: the routes of one `@Site`. */
    public void site(String name, Handler routes) { sites.put(name, routes); }

    /** The routes of a further site, to send requests to without a connection. */
    public Handler handler(String site) {
        Handler routes = sites.get(site);
        if (routes == null) throw new IllegalArgumentException("there is no @Site(\"" + site + "\")");
        return routes;
    }

    @PostInit
    public void start() throws IOException {
        if (handler.isEmpty()) {
            LOG.warn("no Handler component: the HTTP server is not started");
            return;
        }
        for (String name : settings.sites().keySet()) {
            if (!sites.containsKey(name)) throw new IllegalStateException("server.sites." + name + ": there is no @Site(\"" + name + "\")");
        }
        if (!settings.enabled()) return;
        Map<String, Handler> domains = new HashMap<>();
        Map<String, Listen> ports = new LinkedHashMap<>();
        sites.forEach((name, routes) -> {
            String at = "server.sites." + name + ".";      // read key by key, so that environment variables work
            Optional<String> port = properties.get(at + "port");
            Optional<String> domain = properties.get(at + "domain");
            if (port.isPresent() == domain.isPresent()) {
                throw new IllegalStateException("@Site(\"" + name + "\") needs either " + at + "port or " + at + "domain");
            }
            if (domain.isPresent()) {
                for (String one : domain.get().split(",", -1)) {
                    if (one.isBlank()) throw new IllegalStateException(at + "domain is a host name, or several with a comma between them");
                    if (domains.put(domainOf(one), routes) != null) throw new IllegalStateException("two sites answer for " + one.strip());
                }
            } else {
                // a test asks for any free port with server.port=0, and means all of them
                int number = settings.port() == 0 ? 0 : Integer.parseInt(port.get().strip());
                ports.put(name, new Listen(number, properties.get(at + "host").or(settings::host)));
            }
        });
        Handler main = handler.get();
        Handler first = domains.isEmpty() ? main : new Domains(domains, main);
        boolean started = false;
        try {
            server = run(first, settings.port(), settings.host());
            for (var site : ports.entrySet()) {
                HttpServer own = run(sites.get(site.getKey()), site.getValue().port(), site.getValue().host());
                siteServers.put(site.getKey(), own);
                LOG.info("site {} on port {}", site.getKey(), own.port());
            }
            started = true;
            Container.keepRunning();
        } finally {
            if (!started) stop();
        }
    }

    private record Listen(int port, Optional<String> host) { }

    /** Which site a request is for. */
    private record Domains(Map<String, Handler> sites, Handler main) implements Handler {
        private Handler of(Request request) { return sites.getOrDefault(domainOf(request.headers().first("Host")), main); }

        @Override public void handle(Exchange exchange) throws Exception { of(exchange.request()).handle(exchange); }

        @Override public long maxBodyBytes(Request head) { return of(head).maxBodyBytes(head); }
    }

    private record Scoped(Handler target) implements Handler {
        @Override public void handle(Exchange exchange) throws Exception { RequestScope.run(() -> target.handle(exchange)); }

        @Override public long maxBodyBytes(Request head) { return target.maxBodyBytes(head); }
    }

    /** A host name without its port and final dot, in lower case. */
    private static String domainOf(String host) {
        if (host == null) return "";
        int colon = host.lastIndexOf(':');
        String name = colon > host.lastIndexOf(']') ? host.substring(0, colon) : host;
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        return name.strip().toLowerCase(Locale.ROOT);
    }

    private HttpServer run(Handler target, int port, Optional<String> host) throws IOException {
        return HttpServer.start(configuration(port, host), new Scoped(target));
    }

    private ServerConfig configuration(int port, Optional<String> host) {
        ServerConfig.Builder b = ServerConfig.builder().port(port);
        host.ifPresent(b::host);
        settings.loops().ifPresent(b::loops);
        settings.backlog().ifPresent(b::backlog);
        settings.maxConnections().ifPresent(b::maxConnections);
        // everybody's connections come from a proxy in front
        settings.maxConnectionsPerAddress().ifPresent(n -> b.maxConnectionsPerAddress(n, proxies.toArray(String[]::new)));
        settings.maxRequestLine().ifPresent(b::maxRequestLine);
        settings.maxHeaderBytes().ifPresent(b::maxHeaderBytes);
        settings.maxHeaderCount().ifPresent(b::maxHeaderCount);
        settings.maxBodyBytes().ifPresent(b::maxBodyBytes);
        settings.maxBufferedBytes().ifPresent(b::maxBufferedBytes);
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

    /** The bound port of a site that has one of its own. */
    public OptionalInt port(String site) {
        HttpServer s = siteServers.get(site);
        return s == null ? OptionalInt.empty() : OptionalInt.of(s.port());
    }

    @PreDispose
    public void stop() {
        siteServers.values().forEach(HttpServer::close);
        siteServers.clear();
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
