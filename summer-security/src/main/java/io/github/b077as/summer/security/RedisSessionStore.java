package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Sessions in Redis, shared by every instance: each authenticated request is one small question. A session holds the version of its
 * user, so that {@link #changed} reaches the others with the next request.
 */
public final class RedisSessionStore extends RedisStore implements SessionStore {
    /*
     * summer:session:<key>     u the user, c when it was made, t when it was used, r whether remembered, v the user's version
     * summer:sessions:<user>   the keys of that user's sessions, by when they were used (see RedisStore)
     * summer:version:<user>    goes up when the user changes
     */
    private static final String LISTED = """
            redis.call('ZADD', KEYS[1], ARGV[1], ARGV[2])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return {redis.call('ZCOUNT', KEYS[1], '-inf', '(+inf'), redis.call('ZRANGEBYSCORE', KEYS[1], '+inf', '+inf')}""";
    private static final String WRITE = """
            redis.call('HSET', KEYS[1], 'u', ARGV[1], 'c', ARGV[2], 't', ARGV[3], 'r', ARGV[4], 'v', ARGV[5])
            redis.call('PEXPIRE', KEYS[1], ARGV[6])""";
    /** These two change a session only if it is there: one that was removed must not come back. */
    private static final String TOUCH = """
            local user = redis.call('HGET', KEYS[1], 'u')
            if user then redis.call('HSET', KEYS[1], 't', ARGV[1]) end
            return user""";
    /** Only ever to a later one: of two changes, the older can arrive last. */
    private static final String SET_VERSION = """
            local v = redis.call('HGET', KEYS[1], 'v')
            if v and tonumber(v) < tonumber(ARGV[1]) then redis.call('HSET', KEYS[1], 'v', ARGV[1]) end""";
    private static final String REMOVE = """
            local user = redis.call('HGET', KEYS[1], 'u')
            if user then redis.call('DEL', KEYS[1]) end
            return user""";
    /** From the clock of Redis, so that a number that a failover lost does not come back. */
    private static final String CHANGED = """
            local time = redis.call('TIME')
            local version = math.max(tonumber(redis.call('GET', KEYS[1]) or '0') + 1, time[1] * 1000000 + time[2])
            version = string.format('%.0f', version)
            redis.call('SET', KEYS[1], version, 'PX', ARGV[1])
            return version""";
    /** A session that is listed and not there this long after it was made was not finished, or has ended. */
    private static final long UNFINISHED = Duration.ofMinutes(5).toMillis();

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

    /* Listed before it is written, and looked at again after: so a logout everywhere, or a change of the user, in between is seen. */
    @Override public void put(String key, Session s) {
        String list = sessions + s.userId();
        String version = Objects.requireNonNullElse((String) call("GET", version(s.userId())), "0");
        List<?> listed = (List<?>) script(LISTED, List.of(list), s.used(), key, longest);
        // what a logout or a login marked, and stopped before it was deleted
        end(list, session, (List<?>) listed.getLast());
        if ((Long) listed.getFirst() > perUser) {
            forgetEnded(list, s.used() - UNFINISHED);
            end(list, session, (List<?>) script(TRIM, List.of(list), perUser, key));
        }
        script(WRITE, List.of(session + key), s.userId(), s.created(), s.used(), s.remembered() ? 1 : 0, version, longest);
        List<Object> now = together(List.of(new Object[] {"ZSCORE", list, key}, new Object[] {"GET", version(s.userId())},
                new Object[] {"PEXPIRE", version(s.userId()), longest}));
        if (!stays(now.getFirst())) {
            call("DEL", session + key);
            call("ZREM", list, key);
        } else if (!Objects.requireNonNullElse(now.get(1), "0").equals(version)) {
            script(SET_VERSION, List.of(session + key), now.get(1));
        }
    }

    /** Takes off the list what has ended by itself, so that it does not count against the limit. */
    private void forgetEnded(String list, long before) {
        List<?> old = (List<?>) call("ZRANGE", list, "-inf", before, "BYSCORE");
        if (old.isEmpty()) return;
        List<Object> there = together(old.stream().map(key -> new Object[] {"EXISTS", session + key}).toList());
        List<Object> gone = new ArrayList<>(List.of("ZREM", list));
        for (int i = 0; i < old.size(); i++) if (there.get(i).equals(0L)) gone.add(old.get(i));
        if (gone.size() > 2) call(gone.toArray());
    }

    @Override public Session get(String key) {
        List<?> s = (List<?>) call("HMGET", session + key, "u", "c", "t", "v", "r");
        return s.getFirst() == null ? null : new Session((String) s.get(0), number(s.get(1)), number(s.get(2)), number(s.get(3)), "1".equals(s.get(4)));
    }

    private static long number(Object text) { return Long.parseLong((String) text); }

    @Override public void touch(String key, long used) {
        Object user = script(TOUCH, List.of(session + key), used);
        // XX and GT: only one that is listed, and one marked to go stays marked
        if (user != null) call("ZADD", sessions + user, "XX", "GT", used, key);
    }

    @Override public void remove(String key) {
        Object user = script(REMOVE, List.of(session + key));
        if (user != null) call("ZREM", sessions + user, key);
    }

    @Override public void removeAll(String userId) { end(sessions + userId, session, markAll(sessions + userId)); }

    @Override public Map<String, Session> list(String userId) {
        List<?> keys = (List<?>) call("ZRANGE", sessions + userId, 0, -1);
        List<Object> found = keys.isEmpty() ? List.of() : together(keys.stream().map(key -> new Object[] {"HMGET", session + key, "c", "t", "r"}).toList());
        Map<String, Session> own = new HashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            List<?> s = (List<?>) found.get(i);
            if (s.getFirst() != null) own.put((String) keys.get(i), new Session(userId, number(s.get(0)), number(s.get(1)), 0, "1".equals(s.get(2))));
        }
        return own;
    }

    @Override public void clear() { removeAllOf("session:", "sessions:"); }

    @Override public void changed(String userId) {
        Object version = script(CHANGED, List.of(version(userId)), longest);
        List<?> keys = (List<?>) call("ZRANGE", sessions + userId, 0, -1);
        if (!keys.isEmpty()) together(keys.stream().map(key -> new Object[] {"EVAL", SET_VERSION, 1, session + key, version}).toList());
    }
}
