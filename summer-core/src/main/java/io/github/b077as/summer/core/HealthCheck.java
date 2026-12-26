package io.github.b077as.summer.core;

import java.util.Locale;

/**
 * Something the application cannot work without. A component that implements it is asked by {@code GET /health}, which
 * {@code summer-monitor} serves; a check that throws makes the answer "down".
 *
 * <pre>{@code
 * @Component
 * public class PaymentsCheck implements HealthCheck {
 *     @Override
 *     public void check() throws Exception {
 *         payments.ping();
 *     }
 * }
 * }</pre>
 */
public interface HealthCheck {
    /** Returns if all is well. It runs on a virtual thread, and is interrupted after {@code health.timeout}. */
    void check() throws Exception;

    /** For the log and the metrics: {@code payments} for a class {@code PaymentsCheck}. */
    default String name() {
        String name = getClass().getSimpleName().replaceFirst("(?<=.)(Health)?Check$", "");
        return name.isEmpty() ? "check" : name.replaceAll("(?<=[a-z0-9])(?=[A-Z])", "-").toLowerCase(Locale.ROOT);
    }

    /** What {@link #check} does, for {@link #of}. */
    interface Check {
        void run() throws Exception;
    }

    /** A check without a class of its own, for a {@code @Provide} method. */
    static HealthCheck of(String name, Check check) {
        return new HealthCheck() {
            @Override public void check() throws Exception { check.run(); }

            @Override public String name() { return name; }
        };
    }
}
