package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.When;

import java.util.LinkedHashMap;
import java.util.Map;

/** At most {@code LIMIT} sessions; past that, the one unused longest is dropped. */
@Component
@When(missing = SessionStore.class)
public class MemorySessionStore implements SessionStore {
    static final int LIMIT = 100_000;

    private final Map<String, Session> sessions = new LinkedHashMap<>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<String, Session> eldest) { return size() > LIMIT; }
    };

    public MemorySessionStore() { }

    @Override public synchronized void put(String key, Session session) { sessions.put(key, session); }

    @Override public synchronized Session get(String key) { return sessions.get(key); }

    @Override public synchronized void remove(String key) { sessions.remove(key); }

    @Override public synchronized void removeAll(String userId) { sessions.values().removeIf(s -> s.userId().equals(userId)); }
}
