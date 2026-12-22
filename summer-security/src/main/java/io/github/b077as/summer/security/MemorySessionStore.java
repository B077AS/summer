package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.When;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * At most {@code PER_USER} sessions for one user, so that no account can push the others out, and {@code LIMIT} in all.
 * Past either, the one unused longest is dropped.
 */
@Component
@When(missing = SessionStore.class)
public class MemorySessionStore implements SessionStore {
    static final int LIMIT = 100_000;
    static final int PER_USER = 50;

    private final Map<String, Session> sessions = new LinkedHashMap<>(64, 0.75f, true);
    private final Map<String, Set<String>> byUser = new HashMap<>();

    public MemorySessionStore() { }

    @Override public synchronized void put(String key, Session session) {
        sessions.put(key, session);
        Set<String> keys = byUser.computeIfAbsent(session.userId(), id -> new LinkedHashSet<>());
        keys.add(key);
        if (keys.size() > PER_USER) {
            String oldest = null;
            long used = Long.MAX_VALUE;
            for (Map.Entry<String, Session> entry : sessions.entrySet()) {   // in order of use
                if (keys.contains(entry.getKey()) && entry.getValue().used() < used) {
                    oldest = entry.getKey();
                    used = entry.getValue().used();
                }
            }
            remove(oldest);
        }
        if (sessions.size() > LIMIT) {
            Iterator<String> eldest = sessions.keySet().iterator();
            remove(eldest.next());
        }
    }

    @Override public synchronized Session get(String key) { return sessions.get(key); }

    @Override public synchronized void touch(String key, long used) {
        sessions.computeIfPresent(key, (k, s) -> new Session(s.userId(), s.created(), used));
    }

    @Override public synchronized void remove(String key) {
        Session gone = sessions.remove(key);
        if (gone == null) return;
        byUser.computeIfPresent(gone.userId(), (id, keys) -> {
            keys.remove(key);
            return keys.isEmpty() ? null : keys;
        });
    }

    @Override public synchronized void removeAll(String userId) {
        Set<String> keys = byUser.remove(userId);
        if (keys != null) keys.forEach(sessions::remove);
    }
}
