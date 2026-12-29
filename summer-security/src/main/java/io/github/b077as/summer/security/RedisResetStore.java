package io.github.b077as.summer.security;

import io.github.b077as.summer.core.RedisLink;

import java.util.Optional;

/** Resets under way, in Redis, so that any instance can finish one. */
public final class RedisResetStore extends RedisStore implements ResetStore {
    /*
     * summer:reset:<hash of the token>   when it ends, and the user
     * summer:resetting:<user>            the hash of that user's token
     */
    private final String reset;
    private final String resetting;

    public RedisResetStore(RedisLink redis) {
        super(redis);
        this.reset = key("reset:");
        this.resetting = key("resetting:");
    }

    /* A user has one token. Named as the user's first, then written, then looked at again: of two at once, one is left. */
    @Override public void put(String userId, String hash, long expires) {
        Object before = call("SET", resetting + userId, hash, "PXAT", expires, "GET");
        if (before != null && !before.equals(hash)) call("DEL", reset + before);
        call("SET", reset + hash, expires + " " + userId, "PXAT", expires);
        if (!hash.equals(call("GET", resetting + userId))) call("DEL", reset + hash);
    }

    @Override public Optional<String> find(String hash, long now) {
        String found = (String) call("GET", reset + hash);
        if (found == null) return Optional.empty();
        int space = found.indexOf(' ');
        if (Long.parseLong(found.substring(0, space)) <= now) return Optional.empty();
        String user = found.substring(space + 1);
        return hash.equals(call("GET", resetting + user)) ? Optional.of(user) : Optional.empty();
    }

    @Override public boolean take(String hash) {
        String found = (String) call("GETDEL", reset + hash);      // of two at once, one gets it
        if (found == null) return false;
        // only the one named as the user's counts: a server that stopped, or a failover, can leave an older one behind
        return call("DELEX", resetting + found.substring(found.indexOf(' ') + 1), "IFEQ", hash).equals(1L);
    }
}
