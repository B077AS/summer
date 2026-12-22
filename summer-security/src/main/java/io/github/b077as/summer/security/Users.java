package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Provider;
import io.github.b077as.summer.core.Start;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Users as the logins see them, cached if {@code security.users.cache} says so. Call {@link #forget} after changing one.
 */
@Component
public class Users {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final int CACHED = 10_000;

    private record Cached(User user, long until, long version) { }

    private final UserStore store;
    private final Optional<SessionStore> sessions;
    private final Optional<RefreshStore> refreshTokens;
    private final Provider<SecurityGuard> guard;   // the guard asks us who is calling, so it is built after us
    private final long cacheFor;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final AtomicLong forgotten = new AtomicLong();

    public Users(UserStore store, Optional<SessionStore> sessions, Optional<RefreshStore> refreshTokens,
                 Provider<SecurityGuard> guard, @Config("security.users.cache") @Default("0s") Duration cache) {
        this.store = store;
        this.sessions = sessions;
        this.refreshTokens = refreshTokens;
        this.guard = guard;
        this.cacheFor = cache.toMillis();
    }

    @Start
    public void report() {
        LOG.log(System.Logger.Level.INFO, "security: users are " + (cacheFor == 0 ? "read on each request that needs them"
                : "cached for " + Duration.ofMillis(cacheFor) + " on this instance"));
    }

    Optional<? extends User> byId(String id) { return byId(id, -1); }

    /** {@code version} is what a shared session store says it is now, or -1 when the caller has no way to know. */
    Optional<? extends User> byId(String id, long version) {
        if (cacheFor == 0) return store.byId(id);
        long now = System.currentTimeMillis();
        Cached cached = cache.get(id);
        if (cached != null && now < cached.until && (version < 0 || cached.version == version)) return Optional.of(cached.user);
        long before = forgotten.get();
        Optional<? extends User> found = store.byId(id);
        if (found.isPresent()) {
            if (cache.size() >= CACHED) cache.clear();
            cache.put(id, new Cached(found.get(), now + cacheFor, version));
            if (forgotten.get() != before) cache.remove(id);   // forgotten while we were reading: what we read may be old
        }
        return found;
    }

    /** Ends every session and refresh token of a user and closes their sockets: after a ban, or a changed password. */
    public void logoutAll(String userId) {
        sessions.ifPresent(s -> {
            s.removeAll(userId);
            s.removeAll(Sessions.ENROL + userId);
        });
        refreshTokens.ifPresent(s -> s.revokeAll(userId));
        forget(userId);
    }

    /** Call after changing a user, so that nothing goes on using what was read before, here or on another instance. */
    public void forget(String userId) {
        sessions.ifPresent(s -> s.changed(userId));
        forgotten.incrementAndGet();
        cache.remove(userId);
        guard.get().recheckSockets(userId);
    }

    /** Ends every session and refresh token there is: after a leaked database, say. */
    public void logoutEveryone() {
        sessions.ifPresent(SessionStore::clear);
        refreshTokens.ifPresent(RefreshStore::clear);
        forgotten.incrementAndGet();
        cache.clear();
        guard.get().recheckSockets();
    }

    void closeSockets(String userId) { guard.get().recheckSockets(userId); }
}
