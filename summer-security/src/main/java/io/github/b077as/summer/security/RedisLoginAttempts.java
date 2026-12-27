package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;

import java.util.List;

/**
 * The limits of {@link MemoryLoginAttempts}, counted in Redis for all instances together, by its clock. Logins and addresses are
 * stored hashed.
 */
public final class RedisLoginAttempts extends RedisStore implements LoginAttempts {
    /*
     * summer:login:<hash>     how many attempts, for a quarter of an hour from the first one
     * summer:devices:<hash>   the devices known for a login, by when that ends
     */
    private static final String TRUSTED = """
            local time = redis.call('TIME')
            local now = time[1] * 1000 + math.floor(time[2] / 1000)
            local until_ = ARGV[1] ~= '' and redis.call('ZSCORE', KEYS[1], ARGV[1])
            local trusted = until_ and tonumber(until_) > now
            """;
    private static final String ATTEMPT = TRUSTED + """
            local keys, limits = {2}, {ARGV[3]}
            -- the address first: one that is locked out must not add a count for each login it makes up
            if not trusted then keys, limits = {3, 4, 5}, {ARGV[3] * 4, ARGV[3] * 20, ARGV[3]} end
            for i, k in ipairs(keys) do
                if tonumber(redis.call('GET', KEYS[k]) or '0') >= tonumber(limits[i]) then
                    return math.max(1, redis.call('PTTL', KEYS[k]))
                end
            end
            for _, k in ipairs(keys) do
                redis.call('INCR', KEYS[k])
                redis.call('PEXPIRE', KEYS[k], ARGV[2], 'NX')
            end
            return 0""";
    private static final String SUCCEEDED = TRUSTED + """
            if trusted then
                redis.call('DEL', KEYS[2])
            else
                redis.call('DEL', KEYS[5])
                for _, k in ipairs({3, 4}) do
                    if tonumber(redis.call('GET', KEYS[k]) or '0') > 0 then redis.call('DECR', KEYS[k]) end
                end
            end
            if ARGV[1] ~= '' then
                redis.call('ZADD', KEYS[1], string.format('%.0f', now + ARGV[2]), ARGV[1])
                redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', string.format('%.0f', now))
                redis.call('ZREMRANGEBYRANK', KEYS[1], 0, -1 - ARGV[3])
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end""";

    private final int perPair;

    public RedisLoginAttempts(RedisLink redis, int perPair) {
        super(redis);
        if (perPair < 1) throw new IllegalArgumentException("security.login.attempts is at least 1");
        this.perPair = perPair;
    }

    private List<String> keys(String login, String address, String device) {
        return List.of(key("devices:" + Secrets.sha256(login)), count("d:" + device + ' ' + login), count("a:" + address), count("l:" + login), count("p:" + address + ' ' + login));
    }

    private String count(String what) { return key("login:" + Secrets.sha256(what)); }

    @Override public long attempt(String login, String address, String device) {
        long wait = (Long) script(ATTEMPT, keys(login, address, device), device == null ? "" : device, MemoryLoginAttempts.WINDOW, perPair);
        return (wait + 999) / 1000;
    }

    @Override public void succeeded(String login, String address, String device) {
        script(SUCCEEDED, keys(login, address, device), device == null ? "" : device, MemoryLoginAttempts.TRUSTED_FOR, MemoryLoginAttempts.DEVICES);
    }
}
