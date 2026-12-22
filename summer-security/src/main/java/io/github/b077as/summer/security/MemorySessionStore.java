package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.When;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * At most {@code security.session.max-per-user} sessions for one user (50; 1 means a new login ends the previous one),
 * so that no account can push the others out, and {@code LIMIT} in all. Past either, the ones unused longest are dropped. Reading and touching take no shared lock.
 */
@Component
@When(missing = SessionStore.class)
public class MemorySessionStore implements SessionStore {
    static final int LIMIT = 100_000;
    private final int perUser;

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> byUser = new HashMap<>();   // guarded by this

    public MemorySessionStore(@Config("security.session.max-per-user") @Default("50") int perUser) {
        if (perUser < 1) throw new IllegalArgumentException("security.session.max-per-user is at least 1");
        this.perUser = perUser;
    }

    @Override public synchronized void put(String key, Session session) {
        sessions.put(key, session);
        Set<String> keys = byUser.computeIfAbsent(session.userId(), id -> new LinkedHashSet<>());
        keys.add(key);
        if (keys.size() > perUser) {
            keys.stream().filter(k -> !k.equals(key))
                    .min(Comparator.comparingLong((String k) -> sessions.get(k).used()))
                    .ifPresent(this::remove);
        }
        if (sessions.size() > LIMIT) {   // a hundredth at once, so that a full store does not sort on every login
            sessions.entrySet().stream().map(e -> Map.entry(e.getKey(), e.getValue().used()))
                    .sorted(Map.Entry.comparingByValue()).limit(LIMIT / 100).toList()
                    .forEach(e -> remove(e.getKey()));
        }
    }

    @Override public Session get(String key) { return sessions.get(key); }

    @Override public void touch(String key, long used) {
        sessions.computeIfPresent(key, (k, s) -> new Session(s.userId(), s.created(), used, s.version(), s.remembered()));
    }

    @Override public synchronized void remove(String key) {
        Session gone = sessions.remove(key);
        if (gone == null) return;
        byUser.computeIfPresent(gone.userId(), (id, keys) -> {
            keys.remove(key);
            return keys.isEmpty() ? null : keys;
        });
    }

    @Override public synchronized Map<String, Session> list(String userId) {
        Map<String, Session> own = new HashMap<>();
        for (String key : byUser.getOrDefault(userId, Set.of())) own.put(key, sessions.get(key));
        return own;
    }

    @Override public synchronized void clear() {
        sessions.clear();
        byUser.clear();
    }

    @Override public synchronized void removeAll(String userId) {
        Set<String> keys = byUser.remove(userId);
        if (keys != null) keys.forEach(sessions::remove);
    }
}
