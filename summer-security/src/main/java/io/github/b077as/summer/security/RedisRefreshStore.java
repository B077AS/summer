package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;

import java.util.List;
import java.util.Set;

/** Refresh tokens in Redis, shared by every instance. Of two that are given the same token at once, one can use it. */
public final class RedisRefreshStore extends RedisStore implements RefreshStore {
    /*
     * summer:refresh:<login>    u the user, h the hash of the token that works, e when it ends
     * summer:refreshes:<user>   that user's logins, by when they end
     */
    private static final String CREATE = """
            redis.call('HSET', KEYS[1], 'u', ARGV[1], 'h', ARGV[2], 'e', ARGV[3])
            redis.call('PEXPIREAT', KEYS[1], ARGV[3])
            local time = redis.call('TIME')
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', time[1] * 1000)
            redis.call('ZADD', KEYS[2], ARGV[3], ARGV[4])
            local last = redis.call('ZRANGE', KEYS[2], -1, -1, 'WITHSCORES')
            redis.call('PEXPIREAT', KEYS[2], string.format('%.0f', last[2]))
            local over = redis.call('ZCARD', KEYS[2]) - tonumber(ARGV[5])
            for _, login in ipairs(redis.call('ZRANGE', KEYS[2], 0, -1)) do
                if over <= 0 then break end
                if login ~= ARGV[4] then
                    redis.call('ZREM', KEYS[2], login)
                    redis.call('DEL', ARGV[6] .. login)
                    over = over - 1
                end
            end""";
    private static final String ROTATE = """
            local s = redis.call('HMGET', KEYS[1], 'u', 'h', 'e')
            if not s[1] or s[2] ~= ARGV[1] or tonumber(s[3]) <= tonumber(ARGV[3]) then return false end
            redis.call('HSET', KEYS[1], 'h', ARGV[2])
            return s[1]""";
    private static final String REVOKE = """
            local s = redis.call('HMGET', KEYS[1], 'u', 'e')
            if not s[1] then return false end
            redis.call('DEL', KEYS[1])
            redis.call('ZREM', ARGV[2] .. s[1], ARGV[3])
            if tonumber(s[2]) <= tonumber(ARGV[1]) then return false end
            return s[1]""";
    private static final String REVOKE_ALL = """
            local spared = {}
            for i = 2, #ARGV do spared[ARGV[i]] = true end
            for _, login in ipairs(redis.call('ZRANGE', KEYS[1], 0, -1)) do
                if not spared[login] then
                    redis.call('DEL', ARGV[1] .. login)
                    redis.call('ZREM', KEYS[1], login)
                end
            end""";

    private final String refresh;
    private final String refreshes;

    public RedisRefreshStore(RedisLink redis) {
        super(redis);
        this.refresh = key("refresh:");
        this.refreshes = key("refreshes:");
    }

    @Override public void create(String login, String userId, String hash, long expires) {
        script(CREATE, List.of(refresh + login, refreshes + userId), userId, hash, expires, login, MemoryRefreshStore.PER_USER, refresh);
    }

    @Override public String rotate(String login, String hash, String next, long now) { return (String) script(ROTATE, List.of(refresh + login), hash, next, now); }

    @Override public String revoke(String login, long now) { return (String) script(REVOKE, List.of(refresh + login), now, refreshes, login); }

    @Override public void revokeAll(String userId) { revokeOthers(userId, Set.of()); }

    @Override public void revokeOthers(String userId, Set<String> logins) {
        Object[] arguments = new Object[logins.size() + 1];
        arguments[0] = refresh;
        int i = 1;
        for (String login : logins) arguments[i++] = login;
        script(REVOKE_ALL, List.of(refreshes + userId), arguments);
    }

    @Override public void clear() { removeAllOf("refresh:", "refreshes:"); }
}
