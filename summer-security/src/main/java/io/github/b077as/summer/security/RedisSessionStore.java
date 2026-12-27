package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Sessions in Redis, shared by every instance: each authenticated request is one small question. A session holds the version of its
 * user, so that {@link #changed} reaches the others with the next request.
 */
public final class RedisSessionStore extends RedisStore implements SessionStore {
    /*
     * summer:session:<key>     u the user, c when it was made, t when it was used, r whether remembered, v the user's version
     * summer:sessions:<user>   the keys of that user's sessions, by when they were used
     * summer:version:<user>    goes up when the user changes
     */
    private static final String PUT = """
            redis.call('HSET', KEYS[1], 'u', ARGV[1], 'c', ARGV[2], 't', ARGV[3], 'r', ARGV[4], 'v', redis.call('GET', KEYS[3]) or '0')
            redis.call('PEXPIRE', KEYS[1], ARGV[6])
            redis.call('ZADD', KEYS[2], ARGV[3], ARGV[5])
            redis.call('PEXPIRE', KEYS[2], ARGV[6])
            redis.call('PEXPIRE', KEYS[3], ARGV[6])
            local over = redis.call('ZCARD', KEYS[2]) - tonumber(ARGV[7])
            if over > 0 then
                local all = redis.call('ZRANGE', KEYS[2], 0, -1)
                for _, key in ipairs(all) do
                    if redis.call('EXISTS', ARGV[8] .. key) == 0 then
                        redis.call('ZREM', KEYS[2], key)
                        over = over - 1
                    end
                end
                for _, key in ipairs(all) do
                    if over <= 0 then break end
                    if key ~= ARGV[5] and redis.call('ZREM', KEYS[2], key) == 1 then
                        redis.call('DEL', ARGV[8] .. key)
                        over = over - 1
                    end
                end
            end""";
    private static final String TOUCH = """
            local user = redis.call('HGET', KEYS[1], 'u')
            if user then
                redis.call('HSET', KEYS[1], 't', ARGV[1])
                redis.call('ZADD', ARGV[2] .. user, 'XX', ARGV[1], ARGV[3])
            end""";
    private static final String REMOVE = """
            local user = redis.call('HGET', KEYS[1], 'u')
            if user then
                redis.call('DEL', KEYS[1])
                redis.call('ZREM', ARGV[1] .. user, ARGV[2])
            end""";
    private static final String REMOVE_ALL = """
            for _, key in ipairs(redis.call('ZRANGE', KEYS[1], 0, -1)) do redis.call('DEL', ARGV[1] .. key) end
            redis.call('DEL', KEYS[1])""";
    private static final String LIST = """
            local out = {}
            for _, key in ipairs(redis.call('ZRANGE', KEYS[1], 0, -1)) do
                local s = redis.call('HMGET', ARGV[1] .. key, 'c', 't', 'r')
                if s[1] then out[#out + 1] = {key, s[1], s[2], s[3]} end
            end
            return out""";
    private static final String CHANGED = """
            local version = redis.call('INCR', KEYS[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            for _, key in ipairs(redis.call('ZRANGE', KEYS[2], 0, -1)) do
                if redis.call('EXISTS', ARGV[1] .. key) == 1 then redis.call('HSET', ARGV[1] .. key, 'v', version) end
            end""";

    private final long longest;
    private final int perUser;
    private final String session;
    private final String sessions;

    public RedisSessionStore(RedisLink redis, Duration lifetime, Duration remember, int perUser) {
        super(redis);
        if (perUser < 1) throw new IllegalArgumentException("security.session.max-per-user is at least 1");
        this.longest = Math.max(lifetime.toMillis(), remember.toMillis());
        this.perUser = perUser;
        this.session = key("session:");
        this.sessions = key("sessions:");
    }

    private String version(String userId) { return key("version:" + userId); }

    @Override public void put(String key, Session s) {
        script(PUT, List.of(session + key, sessions + s.userId(), version(s.userId())), s.userId(), s.created(), s.used(), s.remembered() ? 1 : 0, key, longest, perUser, session);
    }

    @Override public Session get(String key) {
        List<?> s = (List<?>) call("HMGET", session + key, "u", "c", "t", "v", "r");
        return s.getFirst() == null ? null : new Session((String) s.get(0), number(s.get(1)), number(s.get(2)), number(s.get(3)), "1".equals(s.get(4)));
    }

    private static long number(Object text) { return Long.parseLong((String) text); }

    @Override public void touch(String key, long used) { script(TOUCH, List.of(session + key), used, sessions, key); }

    @Override public void remove(String key) { script(REMOVE, List.of(session + key), sessions, key); }

    @Override public void removeAll(String userId) { script(REMOVE_ALL, List.of(sessions + userId), session); }

    @Override public Map<String, Session> list(String userId) {
        Map<String, Session> own = new HashMap<>();
        for (Object one : (List<?>) script(LIST, List.of(sessions + userId), session)) {
            List<?> s = (List<?>) one;
            own.put((String) s.get(0), new Session(userId, number(s.get(1)), number(s.get(2)), 0, "1".equals(s.get(3))));
        }
        return own;
    }

    @Override public void clear() { removeAllOf("session:", "sessions:"); }

    @Override public void changed(String userId) { script(CHANGED, List.of(version(userId), sessions + userId), session, longest); }
}
