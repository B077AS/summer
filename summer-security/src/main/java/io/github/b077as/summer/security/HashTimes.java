package io.github.b077as.summer.security;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How long checking a password has taken lately, for each kind of hash: a failure lasts as long as the slowest kind. The
 * kinds are apart so that many quick checks do not make us forget how long a slow one takes, which a stranger could use to
 * see again which logins have one.
 */
final class HashTimes {
    private static final long MAX = 2_000_000_000L;
    private static final int KINDS = 32;

    private final Map<String, Long> times = new ConcurrentHashMap<>();

    void took(String hash, long nanos) {
        String kind = kind(hash);
        if (times.size() >= KINDS - 1 && !times.containsKey(kind)) kind = "";
        // forgets slowly, so that one stall does not slow every failure from then on
        times.merge(kind, Math.min(MAX, nanos), (before, now) -> Math.min(MAX, Math.max(now, before - before / 100)));
    }

    long longest() {
        long longest = 0;
        for (long time : times.values()) longest = Math.max(longest, time);
        return longest;
    }

    int kinds() { return times.size(); }

    /** The algorithm and its cost, without salt and hash. */
    private static String kind(String hash) {
        if (hash.startsWith("$2") && hash.length() >= 7) return "$2" + hash.substring(3, 7);
        int end = hash.length();
        for (int parts = 0; parts < 2 && end > 0; parts++) end = hash.lastIndexOf('$', end - 1);
        return end <= 0 ? "" : hash.substring(0, Math.min(end, 64));
    }
}
