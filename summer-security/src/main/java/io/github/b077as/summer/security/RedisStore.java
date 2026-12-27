package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.HttpError;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * What the stores in Redis have in common. Each change is one script, of which others see all or nothing. While Redis is away every
 * answer is 503: not knowing who somebody is must neither let them in nor log them out.
 */
abstract class RedisStore {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final AtomicLong SAID = new AtomicLong(System.nanoTime() - 60_000_000_000L);

    private final RedisLink redis;

    RedisStore(RedisLink redis) { this.redis = redis; }

    final String key(String name) { return redis.key("summer:" + name); }

    final Object script(String lua, List<String> keys, Object... arguments) { return ask(() -> redis.script(lua, keys, arguments)); }

    final Object call(Object... command) { return ask(() -> redis.call(command)); }

    private static <T> T ask(Supplier<T> work) {
        try {
            return work.get();
        } catch (RedisLink.Failure e) {
            long now = System.nanoTime();
            long last = SAID.get();
            // each request asks: one line in ten seconds is enough
            if (now - last > 10_000_000_000L && SAID.compareAndSet(last, now)) LOG.log(System.Logger.Level.ERROR, "Redis is needed to know who is calling: requests are answered with 503", e);
            throw new HttpError(Status.SERVICE_UNAVAILABLE, "try again in a moment");
        }
    }

    /** Removes everything whose name begins with one of these. */
    final void removeAllOf(String... names) {
        for (String name : names) {
            String pattern = key(name).replaceAll("[\\\\*?\\[\\]]", "\\\\$0") + "*";
            Object cursor = "0";
            do {
                List<?> found = (List<?>) call("SCAN", cursor, "MATCH", pattern, "COUNT", 500);
                List<?> keys = (List<?>) found.getLast();
                if (!keys.isEmpty()) {
                    Object[] command = new Object[keys.size() + 1];
                    command[0] = "UNLINK";
                    for (int i = 0; i < keys.size(); i++) command[i + 1] = keys.get(i);
                    call(command);
                }
                cursor = found.getFirst();
            } while (!cursor.equals("0"));
        }
    }
}
