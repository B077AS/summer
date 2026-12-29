package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;

import java.util.List;
import java.util.Set;

/** Refresh tokens in Redis, shared by every instance. Of two that are given the same token at once, one can use it. */
public final class RedisRefreshStore extends RedisStore implements RefreshStore {
    /*
     * summer:refresh:<login>    u the user, h the hash of the token that works, e when it ends
     * summer:refreshes:<user>   that user's logins, by when they end (see RedisStore)
     */
    private static final String LISTED = """
            local time = redis.call('TIME')
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', string.format('%.0f', time[1] * 1000))
            redis.call('ZADD', KEYS[1], ARGV[1], ARGV[2])
            local last = redis.call('ZREVRANGEBYSCORE', KEYS[1], '(+inf', '-inf', 'WITHSCORES', 'LIMIT', 0, 1)
            if last[2] then redis.call('PEXPIREAT', KEYS[1], string.format('%.0f', last[2])) end
            return {redis.call('ZCOUNT', KEYS[1], '-inf', '(+inf'), redis.call('ZRANGEBYSCORE', KEYS[1], '+inf', '+inf')}""";
    private static final String WRITE = """
            redis.call('HSET', KEYS[1], 'u', ARGV[1], 'h', ARGV[2], 'e', ARGV[3])
            redis.call('PEXPIREAT', KEYS[1], ARGV[3])""";
    private static final String ROTATE = """
            local s = redis.call('HMGET', KEYS[1], 'u', 'h', 'e')
            if not s[1] or s[2] ~= ARGV[1] or tonumber(s[3]) <= tonumber(ARGV[3]) then return false end
            redis.call('HSET', KEYS[1], 'h', ARGV[2])
            return s[1]""";
    private static final String REVOKE = """
            local s = redis.call('HMGET', KEYS[1], 'u', 'e')
            if not s[1] then return false end
            redis.call('DEL', KEYS[1])
            return s""";

    private final String refresh;
    private final String refreshes;

    public RedisRefreshStore(RedisLink redis) {
        super(redis);
        this.refresh = key("refresh:");
        this.refreshes = key("refreshes:");
    }

    /* Listed before it is written, and looked at again after, as in RedisSessionStore.put. */
    @Override public void create(String login, String userId, String hash, long expires) {
        String list = refreshes + userId;
        List<?> listed = (List<?>) script(LISTED, List.of(list), expires, login);
        end(list, refresh, (List<?>) listed.getLast());
        if ((Long) listed.getFirst() > MemoryRefreshStore.PER_USER) end(list, refresh, (List<?>) script(TRIM, List.of(list), MemoryRefreshStore.PER_USER, login));
        script(WRITE, List.of(refresh + login), userId, hash, expires);
        if (!stays(call("ZSCORE", list, login))) {
            call("DEL", refresh + login);
            call("ZREM", list, login);
        }
    }

    @Override public String rotate(String login, String hash, String next, long now) { return (String) script(ROTATE, List.of(refresh + login), hash, next, now); }

    @Override public String revoke(String login, long now) {
        List<?> found = (List<?>) script(REVOKE, List.of(refresh + login));
        if (found == null) return null;
        String user = (String) found.getFirst();
        call("ZREM", refreshes + user, login);
        return Long.parseLong((String) found.getLast()) > now ? user : null;
    }

    @Override public void revokeAll(String userId) { revokeOthers(userId, Set.of()); }

    @Override public void revokeOthers(String userId, Set<String> logins) { end(refreshes + userId, refresh, markAll(refreshes + userId, logins.toArray())); }

    @Override public void clear() { removeAllOf("refresh:", "refreshes:"); }
}
