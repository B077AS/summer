package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.Pool;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.scheduler.Jobs;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code summer-monitor}: what strangers see, what they cannot, and that asking costs next to nothing. */
public class MonitorTest {
    @TempDir Path dir;
    private static final String MONITOR = "io.github.b077as.summer.monitor.Monitor.class";
    private static final String TOKEN = "a-token-of-some-length";

    /** What the checks of the compiled applications ask. */
    public static final AtomicInteger ASKED = new AtomicInteger();
    public static volatile String state = "well";

    private Compile compile(String use, String... sources) throws Exception {
        List<String> all = new ArrayList<>(List.of("@Use({" + use + "}) @App public class Main { }"));
        for (String s : sources) all.add("import io.github.b077as.summer.web.*; " + s);
        return new Compile(dir.resolve("app" + System.nanoTime())).sources("t", all.toArray(String[]::new));
    }

    private static final String CHECK = "@Component public class PaymentsCheck implements HealthCheck { public void check() throws Exception {"
            + " io.github.b077as.summer.processor.MonitorTest.ASKED.incrementAndGet();"
            + " switch (io.github.b077as.summer.processor.MonitorTest.state) { case \"broken\" -> throw new java.io.IOException(\"secret host 10.0.0.7\");"
            + " case \"hangs\" -> Thread.sleep(60_000);"
            + " case \"deaf\" -> { while (io.github.b077as.summer.processor.MonitorTest.state.equals(\"deaf\")) try { Thread.sleep(5); } catch (InterruptedException e) { } } default -> { } } } }";
    private static final String API = "@Controller public class Api { private final Metrics metrics; public Api(Metrics metrics) { this.metrics = metrics; }"
            + " @Get(\"/orders/{id}\") String order(int id) { metrics.counter(\"orders\").add(); if (id == 0) throw new Conflict(\"no\"); return \"\" + id; } }";

    private static InProcess.Result get(Container app, String path, String... headers) throws Exception {
        InProcess.Call call = InProcess.get(path);
        for (int i = 0; i < headers.length; i += 2) call.header(headers[i], headers[i + 1]);
        return call.send(app.get(Handler.class));
    }

    @Test void healthSaysUpOrDownAndNothingMore() throws Exception {
        state = "well";
        try (Container app = compile(MONITOR, CHECK).expectSuccess().app("t.MainWiring").property("health.cache", "0s").property("health.timeout", "300ms")
                .property("metrics.open", "true").start()) {
            var up = get(app, "/health");
            assertEquals("200 {\"status\":\"up\"} no-store", up.status() + " " + up.text() + " " + up.header("Cache-Control"));
            for (String bad : new String[] {"broken", "hangs"}) {
                state = bad;
                assertEquals("503 {\"status\":\"down\"}", get(app, "/health").status() + " " + get(app, "/health").text());
                assertEquals(200, get(app, "/health/live").status(), "a restart would not mend it");
                assertTrue(get(app, "/metrics").text().contains("health_check_up{check=\"payments\"} 0\n"));
                state = "well";
                Thread.sleep(50);
                assertEquals(200, get(app, "/health").status(), "well again after " + bad);
            }
        }
    }

    @Test void howeverManyAskTheChecksRunOnce() throws Exception {
        state = "well";
        try (Container app = compile(MONITOR, CHECK).expectSuccess().app("t.MainWiring").property("health.cache", "10s").start()) {
            ASKED.set(0);
            List<CompletableFuture<Integer>> all = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                all.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        return get(app, "/health").status();
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }));
            }
            for (var one : all) assertEquals(200, one.get());
            assertEquals(1, ASKED.get());
        }
        try (Container app = compile(MONITOR, CHECK).expectSuccess().app("t.MainWiring").property("health.cache", "0s").property("health.timeout", "50ms").start()) {
            state = "hangs";
            get(app, "/health");
            state = "well";
        }
    }

    @Test void aCheckThatDoesNotStopIsNotStartedAgain() throws Exception {
        state = "deaf";
        try (Container app = compile(MONITOR, CHECK).expectSuccess().app("t.MainWiring").property("health.cache", "0s").property("health.timeout", "100ms").start()) {
            ASKED.set(0);
            for (int i = 0; i < 3; i++) assertEquals(503, get(app, "/health").status());
            assertEquals(1, ASKED.get(), "one that ignores being interrupted would pile up");
            state = "well";
            Thread.sleep(200);
            assertEquals(200, get(app, "/health").status(), "asked again once it has ended");
        } finally {
            state = "well";
        }
    }

    @Test void metricsNeedTheToken() throws Exception {
        Compile c = compile(MONITOR, API).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals(404, get(app, "/metrics").status(), "closed unless somebody opens it");
            assertEquals(200, get(app, "/health").status());
        }
        try (Container app = c.app("t.MainWiring").property("metrics.token", TOKEN).start()) {
            for (String wrong : new String[] {"", "Bearer", "Bearer ", "Bearer x", TOKEN, "Bearer " + TOKEN + "x", "Basic " + TOKEN}) {
                var refused = get(app, "/metrics", "Authorization", wrong);
                assertEquals("401  Bearer", refused.status() + " " + refused.text() + " " + refused.header("WWW-Authenticate"), wrong);
            }
            assertEquals(401, get(app, "/metrics").status());
            get(app, "/orders/1");
            var seen = get(app, "/metrics", "Authorization", "Bearer " + TOKEN);
            assertEquals("text/plain; version=0.0.4; charset=utf-8", seen.header("Content-Type"));
            assertTrue(seen.text().contains("orders_total 1\n") && seen.text().contains("jvm_memory_used_bytes{area=\"heap\"} ")
                    && seen.text().contains("process_cpu_seconds_total "), seen.text());
            assertEquals(seen.text().lines().filter(l -> l.startsWith("# TYPE")).count(), get(app, "/metrics", "Authorization", "Bearer " + TOKEN).text().lines()
                    .filter(l -> l.startsWith("# TYPE")).count());
        }
        assertThrows(Exception.class, () -> c.app("t.MainWiring").property("metrics.token", "short").start().close());
        assertThrows(Exception.class, () -> c.app("t.MainWiring").property("metrics.token", TOKEN).property("metrics.open", "true").start().close());
    }

    @Test void requestsAreCountedByRoute() throws Exception {
        try (Container app = compile("io.github.b077as.summer.starter.ServerModule.class, " + MONITOR, API).expectSuccess().app("t.MainWiring")
                .property("server.port", "0").property("server.host", "127.0.0.1").property("metrics.open", "true").start();
             HttpClient client = HttpClient.newHttpClient()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            for (String path : new String[] {"/orders/1", "/orders/2", "/orders/0", "/orders/x", "/nothing/1", "/nothing/2"}) ask(client, port, path);
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.getOutputStream().write("GET / HTTP/1.1\nHost: x\n\n".getBytes(StandardCharsets.US_ASCII));
                s.getInputStream().readAllBytes();
            }
            String text = "";
            for (int i = 0; i < 50 && !text.contains("http_server_rejected_total"); i++) {      // written after the answer
                Thread.sleep(20);
                text = ask(client, port, "/metrics");
            }
            String request = "http_server_request_duration_seconds_count{http_request_method=\"GET\",http_route=\"";
            for (String line : new String[] {request + "/orders/{id}\",http_response_status_code=\"200\"} 2", request + "/orders/{id}\",http_response_status_code=\"409\"} 1",
                    request + "/orders/{id}\",http_response_status_code=\"400\"} 1", request + "\",http_response_status_code=\"404\"} 2",
                    "http_server_rejected_total{http_response_status_code=\"400\"} 1"}) {
                assertTrue(text.contains(line + "\n"), line + " is not in\n" + text);
            }
            assertTrue(text.matches("(?s).*\nhttp_server_open_connections [1-9]\n.*"), text);
            assertFalse(text.contains("nothing"), "an address somebody made up is no label");
        }
    }

    private static String ask(HttpClient client, int port, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    @Test void theDatabaseAndTheJobs() throws Exception {
        String url = "jdbc:h2:mem:monitor" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        Compile c = compile("io.github.b077as.summer.data.Database.class, io.github.b077as.summer.scheduler.Scheduler.class, " + MONITOR,
                "@Component public class Work { @io.github.b077as.summer.scheduler.Every(\"1h\") void sweep() { } @io.github.b077as.summer.scheduler.Every(\"1h\") void fail() { throw new IllegalStateException(\"no\"); } }");
        try (Container app = c.expectSuccess().app("t.MainWiring").property("db.url", url).property("db.pool.size", "2").property("db.pool.wait", "100ms")
                .property("db.pools.reports", "3").property("health.cache", "0s").property("metrics.open", "true").start()) {
            Pool pool = app.get(Pool.class);
            assertEquals(200, get(app, "/health").status());
            try (Connection a = pool.getConnection(); Connection b = pool.getConnection()) {
                assertTrue(a != b);
                assertEquals(200, get(app, "/health").status(), "busy is not sick");
                assertThrows(java.sql.SQLException.class, pool::getConnection);
                String text = get(app, "/metrics").text();
                for (String line : new String[] {"db_pool_in_use{database=\"main\",pool=\"main\"} 2", "db_pool_size{database=\"main\",pool=\"main\"} 2",
                        "db_pool_size{database=\"main\",pool=\"reports\"} 3", "db_pool_timeouts_total{database=\"main\",pool=\"main\"} 1", "health_check_up{check=\"database\"} 1"}) {
                    assertTrue(text.contains(line + "\n"), line + " is not in\n" + text);
                }
            }
            for (int i = 0; i < 10; i++) assertEquals(200, get(app, "/health").status(), "each check gives its connection back");
            assertEquals(0, pool.inUse());
            Jobs jobs = app.get(Jobs.class);
            for (var job : jobs.list()) jobs.runNow(job.name());
            String text = "";
            for (int i = 0; i < 200 && !(text.contains("outcome=\"succeeded\"}") && text.contains("outcome=\"failed\"}")); i++) {
                Thread.sleep(25);
                text = get(app, "/metrics").text();
            }
            assertTrue(text.contains("job_duration_seconds_count{job=\"") && text.contains("outcome=\"failed\"} ") && text.contains("outcome=\"succeeded\"} "), text);
        }
    }

    @Test void strangersReachItWhenAllElseIsClosed() throws Exception {
        try (Container app = compile("io.github.b077as.summer.security.Security.class, " + MONITOR, API).expectSuccess().app("t.MainWiring")
                .property("metrics.token", TOKEN).start()) {
            assertEquals(401, get(app, "/orders/1").status());
            assertEquals(200, get(app, "/health").status());
            assertEquals(200, get(app, "/health/live").status());
            assertEquals(401, get(app, "/metrics").status());
            assertEquals(200, get(app, "/metrics", "Authorization", "Bearer " + TOKEN).status());
        }
    }

    @Test void anApplicationsOwnHealthRouteIsNoticed() throws Exception {
        Compile c = compile(MONITOR, "@Controller public class A { @Get(\"/health\") String a() { return \"\"; } }");
        String said = c.ok ? assertThrows(Exception.class, () -> c.app("t.MainWiring").start().close()).toString() : c.errors();
        assertTrue(said.contains("/health"), said);
    }

    @Test void metricsWithoutTheModuleDoNotCompile() throws Exception {
        Compile c = compile("io.github.b077as.summer.starter.ServerModule.class", API);
        assertFalse(c.ok);
        assertTrue(c.errors().contains("Metrics"), c.errors());
    }
}
