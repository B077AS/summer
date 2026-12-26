package io.github.b077as.summer.core;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricsTest {
    private final Metrics metrics = new Metrics();

    private void has(String line) { assertTrue(("\n" + metrics.text()).contains("\n" + line + "\n"), line + " is not in\n" + metrics.text()); }

    @Test void whatPrometheusReads() {
        metrics.describe("orders_total", "two\nlines \\ one");
        metrics.counter("orders", "country", "de").add();
        metrics.counter("orders_total", "country", "de").add(2);
        metrics.counter("orders", "country", "a\"b\\c\nd").add();
        metrics.counter("orders", "country", null).add();
        AtomicInteger queue = new AtomicInteger(7);
        metrics.gauge("queue_length", queue::get);
        metrics.gauge("temperature", () -> 0.5);
        metrics.gauge("broken", () -> { throw new IllegalStateException(); });
        metrics.counter("elsewhere", () -> 12);
        has("# HELP orders_total two\\nlines \\\\ one");
        has("# TYPE orders_total counter");
        has("orders_total{country=\"de\"} 3");
        has("orders_total{country=\"a\\\"b\\\\c\\nd\"} 1");
        has("orders_total{country=\"\"} 1");
        has("# TYPE queue_length gauge");
        has("queue_length 7");
        has("temperature 0.5");
        has("elsewhere_total 12");
        queue.set(8);
        has("queue_length 8");
    }

    @Test void timers() throws Exception {
        Metrics.Timer timer = metrics.timer("payment", "kind", "card");
        assertSame(timer, metrics.timer("payment_seconds", "kind", "card"));
        timer.record(Duration.ofMillis(5));
        timer.record(Duration.ofMillis(6));
        timer.record(Duration.ofSeconds(60));
        assertEquals("x", timer.time(() -> "x"));
        assertThrows(java.io.IOException.class, () -> timer.time(() -> { throw new java.io.IOException(); }));
        has("# TYPE payment_seconds histogram");
        has("payment_seconds_bucket{kind=\"card\",le=\"0.005\"} 3");
        has("payment_seconds_bucket{kind=\"card\",le=\"0.01\"} 4");
        has("payment_seconds_bucket{kind=\"card\",le=\"10\"} 4");
        has("payment_seconds_bucket{kind=\"card\",le=\"+Inf\"} 5");
        has("payment_seconds_count{kind=\"card\"} 5");
        metrics.timer("plain").record(1_500_000_000L);
        has("plain_seconds_bucket{le=\"2.5\"} 1");
        has("plain_seconds_sum 1.5");
    }

    @Test void mistakesAreSaid() {
        metrics.counter("a", "x", "1");
        for (Runnable wrong : new Runnable[] {
                () -> metrics.counter("a", "y", "1"), () -> metrics.counter("a"), () -> metrics.gauge("a_total", () -> 1, "x", "1"),
                () -> metrics.counter("b", "x"), () -> metrics.counter("b c"), () -> metrics.counter("B"), () -> metrics.counter(""),
                () -> metrics.timer("b", "le", "1"), () -> metrics.timer("b", "x", "1", "x", "2"), () -> metrics.counter("b", "x\"", "1"),
                () -> metrics.counter("a", "x", "1").add(-1)}) {
            assertThrows(IllegalArgumentException.class, wrong::run);
        }
        metrics.gauge("g", () -> 1);
        assertThrows(IllegalArgumentException.class, () -> metrics.gauge("g", () -> 2));
    }

    /** A label somebody outside can choose must not fill the memory. */
    @Test void aLabelThatIsAlwaysNewIsCountedTogether() {
        for (int i = 0; i < 5000; i++) metrics.counter("logins", "user", "u" + i).add();
        metrics.counter("logins", "user", "u1").add();
        assertEquals(Metrics.MAX_SERIES + 1, metrics.text().lines().filter(l -> l.startsWith("logins_total{")).count());
        has("logins_total{user=\"other\"} " + (5000 - Metrics.MAX_SERIES));
        has("logins_total{user=\"u1\"} 2");
    }

    @Test void nothingIsLostBetweenThreads() throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        Thread[] threads = new Thread[8];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = Thread.ofVirtual().start(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int i = 0; i < 20_000; i++) {
                    metrics.counter("hits", "n", "" + i % 5).add();
                    metrics.timer("work").record(i);
                }
            });
        }
        go.countDown();
        for (Thread t : threads) t.join();
        for (int n = 0; n < 5; n++) has("hits_total{n=\"" + n + "\"} 32000");
        has("work_seconds_count 160000");
    }

    static final class PaymentsHealthCheck implements HealthCheck {
        @Override public void check() { }
    }

    @Test void aCheckIsNamedAfterItsClass() throws Exception {
        assertEquals("payments", new PaymentsHealthCheck().name());
        assertEquals("check", ((HealthCheck) () -> { }).name().startsWith("metrics-test") ? "check" : "");
        boolean[] ran = {false};
        HealthCheck own = HealthCheck.of("mine", () -> ran[0] = true);
        own.check();
        assertEquals("mine", own.name());
        assertTrue(ran[0]);
        assertFalse(new PaymentsHealthCheck().name().contains("Check"));
    }
}
