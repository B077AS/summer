package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;

import java.util.ArrayList;
import java.util.List;

/**
 * The limits of {@link MemoryLoginAttempts}, counted in Redis for all instances together, by its clock. Logins and addresses are
 * stored hashed.
 * <p>
 * Each counter is looked at and counted in one step, so guesses made at once cannot pass a limit. They are asked one after the
 * other, as they can be on different servers of a Cluster.
 */
public final class RedisLoginAttempts extends RedisStore implements LoginAttempts {
    /*
     * summer:login:<hash>     how many attempts, for a quarter of an hour from the first one
     * summer:devices:<hash>   the devices known for a login, by when that ends
     */
    private static final String TRUSTED = """
            local time = redis.call('TIME')
            local until_ = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if until_ and tonumber(until_) > time[1] * 1000 + math.floor(time[2] / 1000) then return 1 end
            return 0""";
    /** 0, and one more is counted; or how long until the counter is over. */
    private static final String COUNT = """
            if tonumber(redis.call('GET', KEYS[1]) or '0') >= tonumber(ARGV[1]) then return math.max(1, redis.call('PTTL', KEYS[1])) end
            redis.call('INCR', KEYS[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[2], 'NX')
            return 0""";
    private static final String TAKE_BACK = "if tonumber(redis.call('GET', KEYS[1]) or '0') > 0 then redis.call('DECR', KEYS[1]) end";
    private static final String TRUST = """
            local time = redis.call('TIME')
            local now = time[1] * 1000 + math.floor(time[2] / 1000)
            redis.call('ZADD', KEYS[1], string.format('%.0f', now + ARGV[2]), ARGV[1])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', string.format('%.0f', now))
            redis.call('ZREMRANGEBYRANK', KEYS[1], 0, -1 - ARGV[3])
            redis.call('PEXPIRE', KEYS[1], ARGV[2])""";

    private final int perPair;

    public RedisLoginAttempts(RedisLink redis, int perPair) {
        super(redis);
        if (perPair < 1) throw new IllegalArgumentException("security.login.attempts is at least 1");
        this.perPair = perPair;
    }

    private String devices(String login) { return key("devices:" + Secrets.sha256(login)); }

    private String count(String what) { return key("login:" + Secrets.sha256(what)); }

    private boolean trusted(String login, String device) {
        return device != null && script(TRUSTED, List.of(devices(login)), device).equals(1L);
    }

    @Override public long attempt(String login, String address, String device) {
        // the address first: one that is locked out must not add a count for each login it makes up
        List<String> counters = trusted(login, device) ? List.of(count("d:" + device + ' ' + login))
                : List.of(count("a:" + address), count("p:" + address + ' ' + login), count("l:" + login));
        // the login last: what is refused for this address never counts against everybody who knows the name
        int[] limits = counters.size() == 1 ? new int[] {perPair} : new int[] {perPair * 4, perPair, perPair * 20};
        List<String> counted = new ArrayList<>(limits.length);
        for (int i = 0; i < limits.length; i++) {
            long wait = (Long) script(COUNT, List.of(counters.get(i)), limits[i], MemoryLoginAttempts.WINDOW);
            if (wait > 0) {
                for (String before : counted) script(TAKE_BACK, List.of(before));
                return (wait + 999) / 1000;
            }
            counted.add(counters.get(i));
        }
        return 0;
    }

    @Override public void succeeded(String login, String address, String device) {
        if (trusted(login, device)) {
            call("DEL", count("d:" + device + ' ' + login));
        } else {
            call("DEL", count("p:" + address + ' ' + login));
            script(TAKE_BACK, List.of(count("a:" + address)));
            script(TAKE_BACK, List.of(count("l:" + login)));
        }
        if (device != null) script(TRUST, List.of(devices(login)), device, MemoryLoginAttempts.TRUSTED_FOR, MemoryLoginAttempts.DEVICES);
    }
}
