package io.github.b077as.summer.redis;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalLong;

/** Members with a score, the highest first, each ranking under a key. {@link Redis#rankings} makes it. */
public final class Rankings {
    /** One line of a ranking. */
    public record Ranked(String member, double score) { }

    private final Redis redis;
    private final String name;
    private final long lifetime;

    Rankings(Redis redis, String name, long lifetime) {
        this.redis = redis;
        this.name = name;
        this.lifetime = lifetime;
    }

    private String key(Object key) { return name + Redis.text(key); }

    /** Gives it this score, whatever it had. */
    public void put(Object key, String member, double score) { change("ZADD", key(key), score, member); }

    /** Adds to its score, which begins at 0, and returns the new one. */
    public double add(Object key, String member, double more) { return ((Number) change("ZINCRBY", key(key), more, member)).doubleValue(); }

    private Object change(String command, String key, double score, String member) {
        if (lifetime == 0) return redis.call(command, key, score, member);
        return redis.atomic(all -> {
            all.run(command, key, score, member);
            all.run("PEXPIRE", key, lifetime);
        }).getFirst();
    }

    /** The highest scores, the best first. */
    public List<Ranked> top(Object key, int howMany) {
        if (howMany < 1) return List.of();
        List<Ranked> out = new ArrayList<>();
        for (Object line : (List<?>) redis.call("ZRANGE", key(key), 0, howMany - 1, "REV", "WITHSCORES")) {
            List<?> pair = (List<?>) line;
            out.add(new Ranked((String) pair.getFirst(), ((Number) pair.getLast()).doubleValue()));
        }
        return out;
    }

    /** Which place it has: 1 is the best. Empty if it is not in there. */
    public OptionalLong place(Object key, String member) {
        Object place = redis.call("ZREVRANK", key(key), member);
        return place == null ? OptionalLong.empty() : OptionalLong.of((Long) place + 1);
    }

    public OptionalDouble score(Object key, String member) {
        Object score = redis.call("ZSCORE", key(key), member);
        return score == null ? OptionalDouble.empty() : OptionalDouble.of(((Number) score).doubleValue());
    }

    /** Whether it was in there. */
    public boolean remove(Object key, String member) { return redis.call("ZREM", key(key), member).equals(1L); }

    public long size(Object key) { return (Long) redis.call("ZCARD", key(key)); }

    /** Removes the whole ranking. */
    public void clear(Object key) { redis.call("UNLINK", key(key)); }
}
