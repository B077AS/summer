package io.github.b077as.summer.redis;

import io.github.b077as.json.Json77;
import io.github.b077as.json.JsonException;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Values of one type, each under a key: a text, a whole number, a UUID, an enum or a date. {@link Redis#values} makes it. They are kept as
 * JSON, without the name of a class, and what is read only ever becomes a {@code T}.
 */
public final class Values<T> {
    private static final Json77 JSON = Json77.builder().build();

    private final Redis redis;
    private final String name;
    private final Type type;
    private final long lifetime;

    Values(Redis redis, String name, Type type, long lifetime) {
        this.redis = redis;
        this.name = name;
        this.type = type;
        this.lifetime = lifetime;
    }

    private String key(Object key) { return name + Redis.text(key); }

    public Optional<T> get(Object key) { return Optional.ofNullable(read(redis.call("GET", key(key)))); }

    /** Those that are there, with one question for all. */
    public <K> Map<K, T> getAll(Collection<K> keys) {
        Map<K, T> out = new LinkedHashMap<>();
        if (keys.isEmpty()) return out;
        List<K> asked = new ArrayList<>(keys);
        Object[] command = new Object[asked.size() + 1];
        command[0] = "MGET";
        for (int i = 0; i < asked.size(); i++) command[i + 1] = key(asked.get(i));
        List<?> found = (List<?>) redis.call(command);
        for (int i = 0; i < asked.size(); i++) if (found.get(i) != null) out.put(asked.get(i), read(found.get(i)));
        return out;
    }

    public boolean has(Object key) { return redis.call("EXISTS", key(key)).equals(1L); }

    /** Writes it, whatever was there. Its lifetime begins again. */
    public void put(Object key, T value) { redis.call(set(key(key), write(value))); }

    /** Only if there is none. Of several that try at once, one gets true. */
    public boolean putIfAbsent(Object key, T value) { return redis.call(set(key(key), write(value), "NX")) != null; }

    /**
     * Changes a value so that nothing gets lost, whoever changes it at the same time on whatever server. {@code change} is called again
     * if somebody else was quicker, so it should do nothing but make the new value.
     *
     * @param first  what to begin with if there is none
     * @param change gets the value and returns the new one, or null to remove it
     * @return the new value, or null
     */
    public T update(Object key, Supplier<? extends T> first, UnaryOperator<T> change) {
        String at = key(key);
        long until = System.nanoTime() + redis.timeout();
        ReentrantLock turn = redis.turn(at);
        // only so that it goes quicker: whoever does not get it goes on without
        boolean mine = false;
        try {
            mine = turn.tryLock(20, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            while (true) {
                Object before = redis.call("GET", at);
                T value = change.apply(before == null ? first.get() : read(before));
                boolean done;
                if (value == null) done = before == null || redis.call("DELEX", at, "IFEQ", before).equals(1L);
                else done = redis.call(before == null ? set(at, write(value), "NX") : set(at, write(value), "IFEQ", before)) != null;
                if (done) return value;
                if (System.nanoTime() - until > 0) throw new RedisException("too many change " + name + "... at the same time: it was not changed");
            }
        } finally {
            if (mine) turn.unlock();
        }
    }

    /** Removes it and returns what it was. Of several that try at once, one gets it. */
    public Optional<T> take(Object key) { return Optional.ofNullable(read(redis.call("GETDEL", key(key)))); }

    /** Whether there was one. */
    public boolean remove(Object key) { return redis.call("DEL", key(key)).equals(1L); }

    private Object[] set(String key, String value, Object... condition) {
        Object[] out = new Object[3 + condition.length + (lifetime == 0 ? 0 : 2)];
        out[0] = "SET";
        out[1] = key;
        out[2] = value;
        System.arraycopy(condition, 0, out, 3, condition.length);
        if (lifetime != 0) {
            out[out.length - 2] = "PX";
            out[out.length - 1] = lifetime;
        }
        return out;
    }

    private static String write(Object value) {
        if (value == null) throw new NullPointerException("the value is null: use remove");
        return JSON.write(value);
    }

    @SuppressWarnings("unchecked")
    private T read(Object text) {
        if (text == null) return null;
        try {
            return (T) JSON.bind(JSON.parse((String) text), type);
        } catch (JsonException e) {
            // its message can quote the text
            throw new RedisException("what is kept as " + name + "... is not a " + type.getTypeName() + (e.path() == null ? "" : " at " + e.path()));
        }
    }
}
