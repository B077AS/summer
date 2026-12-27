package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;

import java.time.Duration;
import java.util.List;

/** {@link RateLimiter} counted in Redis for all instances together, by its clock. One number for each key: when its bucket is full again. */
public final class RedisRateLimiter extends RedisStore implements RateLimiter {
    private static final String TAKE = """
            local time = redis.call('TIME')
            local now = time[1] * 1000000 + time[2]
            local interval, burst = tonumber(ARGV[1]), tonumber(ARGV[2])
            local full = math.max(tonumber(redis.call('GET', KEYS[1]) or '0'), now)
            local wait = full - (now + burst - interval)
            if wait > 0 then return wait end
            redis.call('SET', KEYS[1], string.format('%.0f', full + interval), 'PX', string.format('%.0f', math.ceil((full + interval - now) / 1000)))
            return 0""";

    public RedisRateLimiter(RedisLink redis) { super(redis); }

    @Override public void check(String key, int max, Duration window) {
        long interval = RateLimiter.interval(max, window) / 1000;   // microseconds
        long wait = (Long) script(TAKE, List.of(key("rate:" + Secrets.sha256(key))), interval, interval * max);
        if (wait > 0) throw new TooManyAttempts((wait + 999_999) / 1_000_000, "too many requests, try again later");
    }
}
