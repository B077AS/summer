package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.When;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Counts attempts that have not succeeded, in windows of 15 minutes: per login from one address
 * ({@code security.login.attempts}), per address (4 times that) and per login from anywhere (20 times). The first is low
 * and the last high, so that guessing is slow and locking someone else out takes many addresses.
 */
@Component
@When(missing = LoginAttempts.class)
public class MemoryLoginAttempts implements LoginAttempts {
    private static final long WINDOW = 15 * 60_000L;
    private static final int LIMIT = 100_000;

    private record Count(long since, int attempts) { }

    private final int perPair;
    private final Map<String, Count> counts = new LinkedHashMap<>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<String, Count> eldest) { return size() > LIMIT; }
    };

    public MemoryLoginAttempts(@Config("security.login.attempts") @Default("5") int perPair) {
        if (perPair < 1) throw new IllegalArgumentException("security.login.attempts is at least 1");
        this.perPair = perPair;
    }

    @Override public synchronized long attempt(String login, String address) {
        long now = System.currentTimeMillis();
        long wait = Math.max(wait("a:" + address, perPair * 4L, now), wait("l:" + login, perPair * 20L, now));
        wait = Math.max(wait, wait("p:" + address + ' ' + login, perPair, now));
        if (wait > 0) return (wait + 999) / 1000;
        for (String key : new String[]{"a:" + address, "l:" + login, "p:" + address + ' ' + login}) {
            counts.merge(key, new Count(now, 1), (old, one) -> now - old.since >= WINDOW ? one : new Count(old.since, old.attempts + 1));
        }
        return 0;
    }

    @Override public synchronized void succeeded(String login, String address) {
        counts.remove("p:" + address + ' ' + login);
        for (String key : new String[]{"a:" + address, "l:" + login}) {
            counts.computeIfPresent(key, (k, c) -> c.attempts <= 1 ? null : new Count(c.since, c.attempts - 1));
        }
    }

    private long wait(String key, long limit, long now) {
        Count c = counts.get(key);
        return c == null || c.attempts < limit ? 0 : Math.max(0, c.since + WINDOW - now);
    }
}
