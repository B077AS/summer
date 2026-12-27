package io.github.b077as.summer.redis;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Sets of texts, each under a key: who is online, who has voted. {@link Redis#sets} makes it. */
public final class Sets {
    private final Redis redis;
    private final String name;
    private final long lifetime;

    Sets(Redis redis, String name, long lifetime) {
        this.redis = redis;
        this.name = name;
        this.lifetime = lifetime;
    }

    private String key(Object key) { return name + Redis.text(key); }

    /** False if it is in there already. */
    public boolean add(Object key, String member) {
        String at = key(key);
        if (lifetime == 0) return redis.call("SADD", at, member).equals(1L);
        return redis.atomic(all -> {
            all.run("SADD", at, member);
            all.run("PEXPIRE", at, lifetime);
        }).getFirst().equals(1L);
    }

    /** Whether it was in there. */
    public boolean remove(Object key, String member) { return redis.call("SREM", key(key), member).equals(1L); }

    public boolean has(Object key, String member) { return redis.call("SISMEMBER", key(key), member).equals(1L); }

    /** Everything in it, in no order. */
    public Set<String> all(Object key) {
        Set<String> out = new LinkedHashSet<>();
        for (Object member : (List<?>) redis.call("SMEMBERS", key(key))) out.add((String) member);
        return out;
    }

    public long size(Object key) { return (Long) redis.call("SCARD", key(key)); }

    /** Removes the whole set. */
    public void clear(Object key) { redis.call("UNLINK", key(key)); }
}
