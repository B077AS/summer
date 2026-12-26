package io.github.b077as.summer.monitor;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Measured;
import io.github.b077as.summer.core.Metrics;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.ServerListener;

import java.net.SocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Requests by route, never by address: {@code /orders/{id}} is one, whatever is asked for. The names are those of OpenTelemetry. */
@Component
public class HttpMetrics implements ServerListener, Measured {
    private static final String REQUESTS = "http_server_request_duration_seconds";

    private record Key(Method method, String route, int status) { }

    private final Metrics metrics;
    private final Map<Key, Metrics.Timer> timers = new ConcurrentHashMap<>();
    private final LongAdder open = new LongAdder();

    public HttpMetrics(Metrics metrics) { this.metrics = metrics; }

    @Override public void measure(Metrics metrics) {
        metrics.describe(REQUESTS, "requests and how long they took; http_route is empty if there was no route");
        metrics.describe("http_server_rejected_total", "requests refused before any route: malformed or over a limit");
        metrics.describe("http_server_timeouts_total", "connections cut off for being too slow");
        metrics.gauge("http_server_open_connections", open::sum);
    }

    @Override public void connectionOpened(SocketAddress remote) { open.increment(); }

    @Override public void connectionClosed(SocketAddress remote) { open.decrement(); }

    @Override public void requestCompleted(Request request, int status, long nanos) {
        Key key = new Key(request.method(), request.route() == null ? "" : request.route(), status);
        Metrics.Timer timer = timers.get(key);
        if (timer == null) {
            timer = metrics.timer(REQUESTS, "http_request_method", key.method().name(), "http_route", key.route(), "http_response_status_code", String.valueOf(status));
            timers.put(key, timer);
        }
        timer.record(nanos);
    }

    @Override public void requestRejected(SocketAddress remote, int status, String reason) {
        metrics.counter("http_server_rejected", "http_response_status_code", String.valueOf(status)).add();
    }

    @Override public void timedOut(SocketAddress remote, String phase) { metrics.counter("http_server_timeouts", "phase", phase).add(); }
}
