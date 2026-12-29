package io.github.b077as.summer.monitor;

import io.github.b077as.summer.core.Caches;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Measured;
import io.github.b077as.summer.core.Metrics;
import io.github.b077as.summer.core.PostInit;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Get;
import io.github.b077as.summer.web.NotFound;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/** The three routes. The processor registers them as open to everyone, which {@code @Public} would do if this module knew summer-security. */
@Controller
public class MonitorRoutes {
    private static final System.Logger LOG = System.getLogger(MonitorRoutes.class.getName());
    private static final int SHORTEST_TOKEN = 16;
    private static final byte[] UP = "{\"status\":\"up\"}".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] DOWN = "{\"status\":\"down\"}".getBytes(StandardCharsets.US_ASCII);

    private final Health health;
    private final Metrics metrics;
    private final List<Measured> measured;
    private final Events events;
    private final byte[] token;       // null: none
    private final boolean open;
    private boolean jvm;

    public MonitorRoutes(Health health, Metrics metrics, List<Measured> measured, Events events,
                         @Config("metrics.token") @Default("") String token, @Config("metrics.open") @Default("false") boolean open) {
        this.health = health;
        this.metrics = metrics;
        this.measured = measured;
        this.events = events;
        this.open = open;
        String secret = token.strip();
        if (!secret.isEmpty() && open) throw new IllegalArgumentException("metrics.open=true shows the metrics to everybody: leave out metrics.token, or metrics.open");
        if (!secret.isEmpty() && secret.length() < SHORTEST_TOKEN) throw new IllegalArgumentException("metrics.token can be guessed: give it at least " + SHORTEST_TOKEN + " characters");
        this.token = secret.isEmpty() ? null : ("Bearer " + secret).getBytes(StandardCharsets.UTF_8);
    }

    @PostInit
    public void start() {
        for (Measured each : measured) each.measure(metrics);
        events.measure(metrics);
        Container.current(Caches.class).ifPresent(caches -> caches.measure(metrics));
        if (token == null && !open) LOG.log(System.Logger.Level.INFO, "GET /metrics is closed: set metrics.token, or metrics.open=true if only you can reach this server");
    }

    @Get("/health")
    public void health(Response response) {
        boolean up = health.isUp();
        answer(response, up ? Status.OK : Status.SERVICE_UNAVAILABLE, up ? UP : DOWN);
    }

    @Get("/health/live")
    public void live(Response response) { answer(response, Status.OK, UP); }

    private static void answer(Response response, Status status, byte[] body) {
        response.status(status).contentType("application/json").setHeader("Cache-Control", "no-store").body(body);
    }

    @Get("/metrics")
    public void metrics(Request request, Response response) {
        if (!open) {
            if (token == null) throw new NotFound("no such resource");
            String given = request.headers().first("Authorization");
            if (given == null || !MessageDigest.isEqual(token, given.getBytes(StandardCharsets.UTF_8))) {
                response.status(Status.UNAUTHORIZED).setHeader("WWW-Authenticate", "Bearer");
                return;
            }
        }
        response.contentType("text/plain; version=0.0.4; charset=utf-8").setHeader("Cache-Control", "no-store").body(text().getBytes(StandardCharsets.UTF_8));
    }

    /** One at a time: reading costs a little, and nobody needs it twice at once. */
    private synchronized String text() {
        if (!jvm) {
            Jvm.measure(metrics);
            jvm = true;
        }
        return metrics.text();
    }
}
