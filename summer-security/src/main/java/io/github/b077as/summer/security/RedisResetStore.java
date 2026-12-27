package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;

import java.util.List;
import java.util.Optional;

/** Resets under way, in Redis, so that any instance can finish one. */
public final class RedisResetStore extends RedisStore implements ResetStore {
    /*
     * summer:reset:<hash of the token>   when it ends, and the user
     * summer:resetting:<user>            the hash of that user's token
     */
    private static final String PUT = """
            local before = redis.call('GET', KEYS[2])
            if before then redis.call('DEL', ARGV[4] .. before) end
            redis.call('SET', KEYS[1], ARGV[2] .. ' ' .. ARGV[1], 'PXAT', ARGV[2])
            redis.call('SET', KEYS[2], ARGV[3], 'PXAT', ARGV[2])""";
    private static final String TAKE = """
            local found = redis.call('GETDEL', KEYS[1])
            if not found then return 0 end
            local user = ARGV[2] .. string.sub(found, string.find(found, ' ') + 1)
            if redis.call('GET', user) == ARGV[1] then redis.call('DEL', user) end
            return 1""";

    private final String reset;
    private final String resetting;

    public RedisResetStore(RedisLink redis) {
        super(redis);
        this.reset = key("reset:");
        this.resetting = key("resetting:");
    }

    @Override public void put(String userId, String hash, long expires) { script(PUT, List.of(reset + hash, resetting + userId), userId, expires, hash, reset); }

    @Override public Optional<String> find(String hash, long now) {
        String found = (String) call("GET", reset + hash);
        if (found == null) return Optional.empty();
        int space = found.indexOf(' ');
        return Long.parseLong(found.substring(0, space)) > now ? Optional.of(found.substring(space + 1)) : Optional.empty();
    }

    @Override public boolean take(String hash) { return script(TAKE, List.of(reset + hash), hash, resetting).equals(1L); }
}
