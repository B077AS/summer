package io.github.b077as.summer.monitor;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.HealthCheck;
import io.github.b077as.summer.core.Measured;
import io.github.b077as.summer.core.Metrics;

import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Asks the checks, all at the same time. An answer is good for {@code health.cache}, and whoever comes while the checks run
 * waits for that answer: however many ask, the checks run once.
 */
@Component
public class Health implements Measured {
    private static final System.Logger LOG = System.getLogger(Health.class.getName());

    private static final class Watched {
        final HealthCheck check;
        final String name;
        /** The last run, which may still hang although it was told to stop. */
        volatile FutureTask<Void> run;
        volatile Thread thread;
        volatile boolean up = true;

        Watched(HealthCheck check, String name) {
            this.check = check;
            this.name = name;
        }
    }

    private final List<Watched> checks = new ArrayList<>();
    private final long timeout;
    private final long cache;
    private final ReentrantLock asking = new ReentrantLock();
    private volatile long asked;
    private volatile boolean known;
    private volatile boolean up;

    public Health(List<HealthCheck> checks, @Config("health.timeout") @Default("5s") Duration timeout,
                  @Config("health.cache") @Default("1s") Duration cache) {
        if (timeout.toMillis() < 1) throw new IllegalArgumentException("health.timeout is at least 1ms");
        if (cache.isNegative()) throw new IllegalArgumentException("health.cache is not negative");
        this.timeout = timeout.toNanos();
        this.cache = cache.toNanos();
        Set<String> names = new HashSet<>();
        for (HealthCheck check : checks) {
            String name = check.name();
            for (int n = 2; !names.add(name); n++) name = check.name() + "-" + n;
            this.checks.add(new Watched(check, name));
        }
    }

    /** Whether every check is well. */
    public boolean isUp() {
        if (fresh()) return up;
        asking.lock();             // whoever has it gives it back within the timeout
        try {
            if (!fresh()) {
                up = ask();
                asked = System.nanoTime();
                known = true;
            }
            return up;
        } finally {
            asking.unlock();
        }
    }

    private boolean fresh() { return known && System.nanoTime() - asked < cache; }

    private boolean ask() {
        long end = System.nanoTime() + timeout;
        for (Watched w : checks) {
            // never two of the same at once: one that does not stop when it is told to would pile up
            if (w.thread != null && w.thread.isAlive() && (!w.run.isDone() || w.run.isCancelled())) continue;
            FutureTask<Void> run = new FutureTask<>(() -> {
                w.check.check();
                return null;
            });
            w.run = run;
            w.thread = Thread.ofVirtual().name("health-" + w.name).start(run);
        }
        boolean all = true;
        for (Watched w : checks) all &= result(w, end);
        return all;
    }

    private boolean result(Watched w, long end) {
        Throwable failure = null;
        String why = "failed";
        try {
            w.run.get(Math.max(1, end - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            failure = e.getCause();
        } catch (CancellationException e) {          // told to stop an earlier time, and still running
            why = "still has not ended";
            failure = e;
        } catch (TimeoutException e) {
            why = "gave no answer within " + timeout / 1_000_000 + " ms";
            failure = e;
            w.run.cancel(true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            why = "was interrupted";
            failure = e;
        }
        boolean now = failure == null;
        if (now != w.up) {             // once, not each time somebody asks
            if (now) LOG.log(Level.INFO, "health check " + w.name + " is well again");
            else if (failure instanceof TimeoutException) LOG.log(Level.WARNING, "health check " + w.name + " " + why);
            else LOG.log(Level.WARNING, "health check " + w.name + " " + why, failure);
        }
        w.up = now;
        return now;
    }

    @Override public void measure(Metrics metrics) {
        metrics.describe("health_check_up", "1 if the check was well the last time, else 0");
        for (Watched w : checks) metrics.gauge("health_check_up", () -> w.up ? 1 : 0, "check", w.name);
    }
}
