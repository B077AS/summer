package io.github.b077as.summer.security;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Counts login attempts that have not succeeded, in windows of 15 minutes: per login from one address, per address, and per
 * login from anywhere. The first is low and the last high, so that guessing is slow and locking someone else out is work.
 * An attempt counts before the password is checked, so parallel guesses cannot slip past.
 */
final class LoginThrottle {
    private static final long WINDOW = 15 * 60_000L;
    private static final int LIMIT = 100_000;

    private record Count(long since, int attempts) { }

    private final int perPair;
    private final Map<String, Count> counts = new LinkedHashMap<>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<String, Count> eldest) { return size() > LIMIT; }
    };

    LoginThrottle(int perPair) { this.perPair = perPair; }

    synchronized void attempt(String login, String address) {
        long now = System.currentTimeMillis();
        long wait = Math.max(wait("a:" + address, perPair * 4, now), wait("l:" + login, perPair * 20, now));
        wait = Math.max(wait, wait("p:" + address + ' ' + login, perPair, now));
        if (wait > 0) throw new TooManyAttempts((wait + 999) / 1000);
        for (String key : new String[]{"a:" + address, "l:" + login, "p:" + address + ' ' + login}) {
            counts.merge(key, new Count(now, 1), (old, one) -> now - old.since >= WINDOW ? one : new Count(old.since, old.attempts + 1));
        }
    }

    synchronized void succeeded(String login, String address) {
        counts.remove("p:" + address + ' ' + login);
        for (String key : new String[]{"a:" + address, "l:" + login}) {
            counts.computeIfPresent(key, (k, c) -> c.attempts <= 1 ? null : new Count(c.since, c.attempts - 1));
        }
    }

    private long wait(String key, int limit, long now) {
        Count c = counts.get(key);
        return c == null || c.attempts < limit ? 0 : Math.max(0, c.since + WINDOW - now);
    }
}
