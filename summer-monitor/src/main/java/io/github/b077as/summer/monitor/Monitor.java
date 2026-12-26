package io.github.b077as.summer.monitor;

import io.github.b077as.summer.core.HealthCheck;
import io.github.b077as.summer.core.Metrics;
import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Provide;
import io.github.b077as.summer.core.Use;

/**
 * {@code @Use(Monitor.class)}: the application tells how it is.
 * <ul>
 * <li>{@code GET /health} is 200, or 503 while a {@link HealthCheck} fails. The database of {@code summer-data} has one.</li>
 * <li>{@code GET /health/live} is 200 as long as the application answers at all.</li>
 * <li>{@code GET /metrics} has the {@link Metrics} for Prometheus: requests, connections, the database, jobs, the JVM and
 * your own. It answers only whoever sends {@code metrics.token}, or everybody with {@code metrics.open=true}.</li>
 * </ul>
 * The first two are open to everyone and say nothing more than "up" or "down": which check failed, and why, is in the log.
 * <p>
 * Properties, all optional: {@code health.timeout} (5s), {@code health.cache} (1s), {@code metrics.token}, {@code metrics.open}.
 */
@Module
@Use({MonitorRoutes.class, Health.class, HttpMetrics.class})
public class Monitor {
    private Monitor() { }

    @Provide
    public static Metrics metrics() { return new Metrics(); }
}
