package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.When;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Resets under way, in memory: after a restart the user asks again. */
@Component
@When(missing = ResetStore.class)
public class MemoryResetStore implements ResetStore {
    private static final int LIMIT = 10_000;

    private record Reset(String userId, long expires) { }

    private final Map<String, Reset> byHash = new HashMap<>();
    private final Map<String, String> hashOf = new LinkedHashMap<>();

    public MemoryResetStore() { }

    @Override public synchronized void put(String userId, String hash, long expires) {
        String before = hashOf.remove(userId);
        if (before != null) byHash.remove(before);
        if (hashOf.size() >= LIMIT) byHash.remove(hashOf.remove(hashOf.keySet().iterator().next()));
        hashOf.put(userId, hash);
        byHash.put(hash, new Reset(userId, expires));
    }

    @Override public synchronized Optional<String> find(String hash, long now) {
        return Optional.ofNullable(byHash.get(hash)).filter(r -> now < r.expires).map(Reset::userId);
    }

    @Override public synchronized boolean take(String hash) {
        Reset reset = byHash.remove(hash);
        if (reset == null) return false;
        hashOf.remove(reset.userId);
        return true;
    }
}
