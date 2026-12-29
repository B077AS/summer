package io.github.b077as.summer.core;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** For generated code and modules: the results of all {@link Cached} methods of an application. */
public final class Caches implements Measured {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.cache");
    static final String PREFIX = "summer:cache:";

    private final Map<String, Cache<?>> all = new ConcurrentHashMap<>();
    private final AtomicBoolean paying = new AtomicBoolean();
    /** While components are built nobody knows yet where things are kept, so nothing is. */
    private volatile boolean off = true;
    private volatile RedisLink redis;
    private volatile boolean closed;

    Caches() { }

    /**
     * For generated code, while the component is built.
     *
     * @param shape     changes when the fields of the type do: what an older version stored is not read
     * @param notShared why it cannot be kept outside of this server, or null
     * @param read      gets what {@code write} made. For an {@code Optional}, {@code write} gets what is in it
     */
    @SuppressWarnings("unchecked")
    public static <T> Cache<T> of(String name, Duration lifetime, int max, String shape, String notShared,
                                  Function<Object, String> write, Function<String, ? extends T> read) {
        Caches caches = Container.current(Caches.class).orElseThrow(() -> new IllegalStateException("only the container creates this class"));
        Cache<T> cache = new Cache<>(caches, name, lifetime, max, shape, notShared, write, (Function<String, Object>) read);
        caches.all.put(name, cache);
        caches.check(cache);
        return cache;
    }

    /** What depends on who is asking calls this first: a {@link Cached} method would show it to everybody. */
    public static void refuse(String what) {
        if (Cache.loading()) {
            throw new IllegalStateException(what + " inside a @Cached method: what it returns is kept for everybody. "
                    + "Take what it depends on as a parameter, and check who may see it in the method that calls this one");
        }
    }

    boolean any() { return !all.isEmpty(); }

    boolean off() { return off; }

    RedisLink redis() { return redis; }

    /** @param redis null to keep everything here */
    void open(RedisLink redis) {
        this.redis = redis;
        all.values().forEach(this::check);
        if (redis != null) {
            redis.follow(redis.key(PREFIX), this::changed, () -> all.values().forEach(Cache::empty));
            // what was forgotten last may be there again: nothing from before counts
            redis.failedOver(() -> all.values().forEach(Cache::forgetLater));
            LOG.log(System.Logger.Level.INFO, "cache: shared with the other servers through Redis");
        }
        off = false;
    }

    private void check(Cache<?> cache) {
        if (redis != null && cache.notShared() != null) {
            throw new ConfigException(List.of("cache.store: what " + cache.name() + " returns would not come back from Redis as it was: " + cache.notShared()
                    + ". Return a record of its own, or set cache.store=memory"));
        }
    }

    private void changed(List<String> keys) {
        int start = redis.key(PREFIX).length();
        for (String key : keys) {
            int colon = key.indexOf(':', start);
            Cache<?> cache = all.get(colon < 0 ? key.substring(start) : key.substring(start, colon));
            if (cache == null) continue;
            if (colon < 0) cache.empty();
            else cache.changed(key.substring(colon + 1));
        }
    }

    /** Something could not be forgotten in Redis: the other servers have it until this gets through. */
    void owing() {
        if (closed || !paying.compareAndSet(false, true)) return;
        LOG.log(System.Logger.Level.WARNING, "cache: Redis is away, so the other servers are told later what has changed");
        Thread.ofVirtual().name("summer-cache-forget").start(() -> {
            try {
                while (!closed && all.values().stream().anyMatch(Cache::owes)) {
                    try {
                        Thread.sleep(200);
                        for (Cache<?> cache : all.values()) cache.pay(redis);
                    } catch (InterruptedException | RedisLink.Failure e) {
                        // again
                    }
                }
            } finally {
                paying.set(false);
            }
            if (!closed && all.values().stream().anyMatch(Cache::owes)) owing();        // since the last look
        });
    }

    void close() {
        if (redis != null) {
            for (Cache<?> cache : all.values()) {
                try {
                    cache.pay(redis);
                } catch (RedisLink.Failure e) {
                    LOG.log(System.Logger.Level.WARNING, "cache: Redis is away, so the other servers can have old results of " + cache.name() + " until their time is over");
                }
            }
        }
        closed = true;
    }

    @Override public void measure(Metrics metrics) {
        if (all.isEmpty()) return;
        metrics.describe("cache_hits_total", "calls answered from the memory of this server");
        metrics.describe("cache_shared_hits_total", "calls answered from Redis");
        metrics.describe("cache_loads_total", "calls for which the method ran");
        metrics.describe("cache_size", "results in the memory of this server");
        all.forEach((name, cache) -> {
            metrics.counter("cache_hits", cache.hits::sum, "cache", name);
            metrics.counter("cache_shared_hits", cache.sharedHits::sum, "cache", name);
            metrics.counter("cache_loads", cache.loads::sum, "cache", name);
            metrics.gauge("cache_size", cache::size, "cache", name);
        });
    }
}
