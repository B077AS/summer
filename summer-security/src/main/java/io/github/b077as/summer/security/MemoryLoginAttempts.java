package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.When;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Counts attempts that have not succeeded, in windows of 15 minutes. From a browser that has not logged in before: per login
 * from one address ({@code security.login.attempts}), per address (4 times that) and per login from anywhere (20 times). The
 * first is low and the last high, so that guessing is slow and locking someone else out takes many addresses. From a known
 * browser: per device only, {@code security.login.attempts} of them.
 */
@Component
@When(missing = LoginAttempts.class)
public class MemoryLoginAttempts implements LoginAttempts {
    static final long WINDOW = 15 * 60_000L;
    static final long TRUSTED_FOR = Duration.ofDays(90).toMillis();
    static final int DEVICES = 10;
    private static final int LIMIT = 100_000;

    private record Count(long since, int attempts) { }

    private final int perPair;
    private final Map<String, Count> counts = new HashMap<>();
    private final int limit;
    private final Map<String, Map<String, Long>> devices = bounded(LIMIT);

    public MemoryLoginAttempts(@Config("security.login.attempts") @Default("5") int perPair) { this(perPair, LIMIT); }

    /** With a size a test chooses. */
    static MemoryLoginAttempts sized(int perPair, int limit) { return new MemoryLoginAttempts(perPair, limit); }

    private MemoryLoginAttempts(int perPair, int limit) {
        if (perPair < 1) throw new IllegalArgumentException("security.login.attempts is at least 1");
        this.perPair = perPair;
        this.limit = limit;
    }

    synchronized int size() { return counts.size(); }

    /** Windows that are over hold nothing; if that is not enough, the lowest counts go until a tenth is free, never a full one first. */
    private void sweep(long now) {
        counts.values().removeIf(c -> now - c.since >= WINDOW);
        int spare = counts.size() - (limit - limit / 10);
        if (spare <= 0) return;
        int[] attempts = counts.values().stream().mapToInt(Count::attempts).sorted().toArray();
        int last = attempts[spare - 1];
        for (var each = counts.values().iterator(); each.hasNext() && spare > 0; ) {
            if (each.next().attempts <= last) {
                each.remove();
                spare--;
            }
        }
    }

    @Override public synchronized long attempt(String login, String address, String device) {
        long now = System.currentTimeMillis();
        String[] keys;
        long[] limits;
        if (trusted(login, device, now)) {
            keys = new String[]{"d:" + device + ' ' + login};
            limits = new long[]{perPair};
        } else {
            keys = new String[]{"p:" + address + ' ' + login, "a:" + address, "l:" + login};
            limits = new long[]{perPair, perPair * 4L, perPair * 20L};
        }
        long wait = 0;
        for (int i = 0; i < keys.length; i++) wait = Math.max(wait, wait(keys[i], limits[i], now));
        if (wait > 0) return (wait + 999) / 1000;
        for (String key : keys) {
            counts.merge(key, new Count(now, 1), (old, one) -> now - old.since >= WINDOW ? one : new Count(old.since, old.attempts + 1));
        }
        if (counts.size() > limit) sweep(now);
        return 0;
    }

    @Override public synchronized void succeeded(String login, String address, String device) {
        long now = System.currentTimeMillis();
        if (trusted(login, device, now)) {
            counts.remove("d:" + device + ' ' + login);
        } else {
            counts.remove("p:" + address + ' ' + login);
            for (String key : new String[]{"a:" + address, "l:" + login}) {
                counts.computeIfPresent(key, (k, c) -> c.attempts <= 1 ? null : new Count(c.since, c.attempts - 1));
            }
        }
        if (device != null) devices.computeIfAbsent(login, l -> bounded(DEVICES)).put(device, now + TRUSTED_FOR);
    }

    private boolean trusted(String login, String device, long now) {
        if (device == null) return false;
        Map<String, Long> known = devices.get(login);
        Long until = known == null ? null : known.get(device);
        return until != null && until > now;
    }

    private long wait(String key, long limit, long now) {
        Count c = counts.get(key);
        return c == null || c.attempts < limit ? 0 : Math.max(0, c.since + WINDOW - now);
    }

    /** Drops what was used longest ago. */
    private static <V> Map<String, V> bounded(int limit) {
        return new LinkedHashMap<>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override protected boolean removeEldestEntry(Map.Entry<String, V> eldest) { return size() > limit; }
        };
    }
}
