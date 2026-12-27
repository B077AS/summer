package io.github.b077as.summer.redis;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;

/**
 * For work that one server does at a time, each lock under a key. {@link Redis#locks} makes it.
 * <p>
 * A lock is free again after the time it was made with, even if the work is not done, and Redis can lose what it knows when it
 * fails. So it spares double work, but is no proof: where doing something twice would be wrong, let the database decide.
 */
public final class Locks {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.redis");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Redis redis;
    private final String name;
    private final long longest;

    Locks(Redis redis, String name, long longest) {
        this.redis = redis;
        this.name = name;
        this.longest = longest;
    }

    /** Does {@code work} if nobody has the lock. Else it returns false at once. */
    public boolean run(Object key, Runnable work) { return run(key, Duration.ZERO, work); }

    /** Waits up to {@code patience} for the lock, then does {@code work}. False if it did not get it. */
    public boolean run(Object key, Duration patience, Runnable work) {
        String at = name + Redis.text(key);
        String mine = HexFormat.of().formatHex(random());
        long until = System.nanoTime() + patience.toNanos();
        long pause = 5;
        while (redis.call("SET", at, mine, "NX", "PX", longest) == null) {
            long left = (until - System.nanoTime()) / 1_000_000;
            if (left <= 0) return false;
            try {
                Thread.sleep(Math.min(left, pause));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            pause = Math.min(100, pause * 2);
        }
        try {
            work.run();
        } finally {
            free(at, mine);
        }
        return true;
    }

    private static byte[] random() {
        byte[] out = new byte[16];
        RANDOM.nextBytes(out);
        return out;
    }

    private void free(String at, String mine) {
        try {
            if (redis.call("DELEX", at, "IFEQ", mine).equals(0L)) {
                LOG.log(System.Logger.Level.WARNING, "the work under the lock " + name + "... took longer than the lock lasts (" + longest
                        + " ms): somebody else may have done it at the same time");
            }
        } catch (RedisException e) {
            LOG.log(System.Logger.Level.WARNING, "a lock " + name + "... could not be given back: it is free again after " + longest + " ms", e);
        }
    }
}
