package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.HttpError;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * What the stores in Redis have in common. While Redis is away every answer is 503: not knowing who somebody is must neither let
 * them in nor log them out.
 * <p>
 * A Redis Cluster puts keys on different servers, so a script here touches one key only. What needs several is done in steps, in an
 * order that is safe whatever happens in between. Each user's sessions, or logins, are listed in a sorted set; one that is to go is
 * first marked there with the score {@code +inf}, then deleted, then taken off the list. So a server that stops halfway leaves it
 * listed: whoever adds one can see afterwards that it was marked meanwhile, and the next one that adds finishes the job.
 */
abstract class RedisStore {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final AtomicLong SAID = new AtomicLong(System.nanoTime() - 60_000_000_000L);

    /** Marks everything in the list but ARGV, and returns it. */
    private static final String MARK_ALL = """
            local spared, out = {}, {}
            for i = 1, #ARGV do spared[ARGV[i]] = true end
            for _, key in ipairs(redis.call('ZRANGE', KEYS[1], 0, -1)) do
                if not spared[key] then
                    redis.call('ZADD', KEYS[1], '+inf', key)
                    out[#out + 1] = key
                end
            end
            return out""";
    /** Marks the lowest scores until ARGV[1] are unmarked, ARGV[2] not among them, and returns what it marked. */
    static final String TRIM = """
            local over = redis.call('ZCOUNT', KEYS[1], '-inf', '(+inf') - tonumber(ARGV[1])
            local out = {}
            if over > 0 then
                for _, key in ipairs(redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', '(+inf')) do
                    if over <= 0 then break end
                    if key ~= ARGV[2] then
                        redis.call('ZADD', KEYS[1], '+inf', key)
                        out[#out + 1] = key
                        over = over - 1
                    end
                end
            end
            return out""";
    /** Takes ARGV off the list, as far as it is still marked. */
    private static final String UNLIST = """
            for _, key in ipairs(ARGV) do
                if tonumber(redis.call('ZSCORE', KEYS[1], key) or '0') == math.huge then redis.call('ZREM', KEYS[1], key) end
            end""";

    private final RedisLink redis;

    RedisStore(RedisLink redis) { this.redis = redis; }

    final String key(String name) { return redis.key("summer:" + name); }

    final Object script(String lua, List<String> keys, Object... arguments) { return ask(() -> redis.script(lua, keys, arguments)); }

    final Object call(Object... command) { return ask(() -> redis.call(command)); }

    final List<Object> together(List<Object[]> commands) { return ask(() -> redis.together(commands)); }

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

    /** Whether a score of such a list is that of one that is there and stays: null is gone, infinite is going. */
    static boolean stays(Object score) { return score instanceof Number n && !Double.isInfinite(n.doubleValue()); }

    /** Marks all of a list but {@code spared}, and returns what it marked. */
    final List<?> markAll(String list, Object... spared) { return (List<?>) script(MARK_ALL, List.of(list), spared); }

    /** Deletes what was marked, and takes it off the list. */
    final void end(String list, String prefix, List<?> marked) {
        if (marked.isEmpty()) return;
        List<Object[]> delete = new ArrayList<>(marked.size());
        for (Object key : marked) delete.add(new Object[] {"DEL", prefix + key});
        together(delete);
        script(UNLIST, List.of(list), marked.toArray());
    }

    /** Removes everything whose name begins with one of these. */
    final void removeAllOf(String... names) {
        for (String name : names) {
            String pattern = key(name).replaceAll("[\\\\*?\\[\\]]", "\\\\$0") + "*";
            ask(() -> {
                redis.scan(pattern, keys -> redis.together(keys.stream().map(key -> new Object[] {"UNLINK", key}).toList()));
                return null;
            });
        }
    }
}
