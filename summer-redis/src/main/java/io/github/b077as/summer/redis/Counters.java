package io.github.b077as.summer.redis;

/** Numbers that all servers count together, each under a key. {@link Redis#counters} makes it. */
public final class Counters {
    private final Redis redis;
    private final String name;
    private final long lifetime;

    Counters(Redis redis, String name, long lifetime) {
        this.redis = redis;
        this.name = name;
        this.lifetime = lifetime;
    }

    /** Counts one more, and returns the new number. */
    public long add(Object key) { return add(key, 1); }

    /** @param more may be negative */
    public long add(Object key, long more) {
        String at = name + Redis.text(key);
        if (lifetime == 0) return (Long) redis.call("INCRBY", at, more);
        return (Long) redis.atomic(all -> {
            all.run("INCRBY", at, more);
            all.run("PEXPIRE", at, lifetime, "NX");
        }).getFirst();
    }

    /** 0 if nothing was counted. */
    public long get(Object key) {
        Object number = redis.call("GET", name + Redis.text(key));
        return number == null ? 0 : Long.parseLong((String) number);
    }

    /** Begins again at 0. */
    public void reset(Object key) { redis.call("DEL", name + Redis.text(key)); }
}
