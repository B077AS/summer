package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.When;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** Fixed windows in memory; past 100,000 keys the one used longest ago is forgotten. */
@Component
@When(missing = RateLimiter.class)
public class MemoryRateLimiter implements RateLimiter {
    private static final int LIMIT = 100_000;

    private record Count(long until, int used) { }

    private final Map<String, Count> counts = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<String, Count> eldest) { return size() > LIMIT; }
    };

    public MemoryRateLimiter() { }

    @Override public synchronized void check(String key, int max, Duration window) {
        if (max < 1 || window.toMillis() < 1) throw new IllegalArgumentException("a limit is at least 1 in a positive time");
        long now = System.currentTimeMillis();
        Count count = counts.get(key);
        if (count == null || count.until <= now) {
            counts.put(key, new Count(now + window.toMillis(), 1));
        } else if (count.used >= max) {
            throw new TooManyAttempts((count.until - now + 999) / 1000, "too many requests, try again later");
        } else {
            counts.put(key, new Count(count.until, count.used + 1));
        }
    }
}
