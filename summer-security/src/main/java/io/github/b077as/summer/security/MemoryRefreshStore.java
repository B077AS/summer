package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.When;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** At most {@code PER_USER} logins for one user and {@code LIMIT} in all; past either, the one that ends first goes. */
@Component
@When(missing = RefreshStore.class)
public class MemoryRefreshStore implements RefreshStore {
    static final int LIMIT = 100_000;
    static final int PER_USER = 50;

    private record Entry(String userId, String hash, long expires) { }

    private final Map<String, Entry> logins = new HashMap<>();
    private final Map<String, Map<String, Long>> byUser = new HashMap<>();

    public MemoryRefreshStore() { }

    @Override public synchronized void create(String login, String userId, String hash, long expires) {
        logins.put(login, new Entry(userId, hash, expires));
        Map<String, Long> own = byUser.computeIfAbsent(userId, id -> new HashMap<>());
        own.put(login, expires);
        if (own.size() > PER_USER) remove(own.entrySet().stream().filter(e -> !e.getKey().equals(login))
                .min(Map.Entry.comparingByValue()).orElseThrow().getKey());
        if (logins.size() > LIMIT) {
            logins.entrySet().stream().map(e -> Map.entry(e.getKey(), e.getValue().expires))
                    .sorted(Map.Entry.comparingByValue()).limit(LIMIT / 100).toList().forEach(e -> remove(e.getKey()));
        }
    }

    @Override public synchronized String rotate(String login, String hash, String next, long now) {
        Entry entry = logins.get(login);
        if (entry == null || entry.expires <= now || !entry.hash.equals(hash)) return null;
        logins.put(login, new Entry(entry.userId, next, entry.expires));
        return entry.userId;
    }

    @Override public synchronized String revoke(String login, long now) {
        Entry gone = remove(login);
        return gone == null || gone.expires <= now ? null : gone.userId;
    }

    @Override public synchronized void revokeAll(String userId) {
        Map<String, Long> own = byUser.remove(userId);
        if (own != null) own.keySet().forEach(logins::remove);
    }

    @Override public synchronized void revokeOthers(String userId, Set<String> logins) {
        for (String login : List.copyOf(byUser.getOrDefault(userId, Map.of()).keySet())) if (!logins.contains(login)) remove(login);
    }

    @Override public synchronized void clear() {
        logins.clear();
        byUser.clear();
    }

    private Entry remove(String login) {
        Entry gone = logins.remove(login);
        if (gone != null) {
            byUser.computeIfPresent(gone.userId, (id, own) -> {
                own.remove(login);
                return own.isEmpty() ? null : own;
            });
        }
        return gone;
    }
}
