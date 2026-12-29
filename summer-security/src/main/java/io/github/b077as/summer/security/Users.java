package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.CurrentTransaction;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Provider;
import io.github.b077as.summer.core.PostInit;

import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

    /** The sessions and refresh tokens that one transaction started. */
    private record Started(Set<String> keys) { }

    private final UserStore store;
    private final Optional<SessionStore> sessions;
    private final Optional<RefreshStore> refreshTokens;
    private final Provider<SecurityGuard> guard;   // the guard asks us who is calling, so it is built after us
    private final long cacheFor;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final AtomicLong forgotten = new AtomicLong();
    /** Tells the other servers to look again at a user they hold a socket of. Without it they do so by themselves, only later. */
    private final Events.Relay others;

    public Users(UserStore store, Optional<SessionStore> sessions, Optional<RefreshStore> refreshTokens,
                 Provider<SecurityGuard> guard, Events events, @Config("security.users.cache") @Default("0s") Duration cache) {
        this.store = store;
        this.sessions = sessions;
        this.refreshTokens = refreshTokens;
        this.guard = guard;
        this.cacheFor = cache.toMillis();
        this.others = events.relay("summer.users", this::told);
    }

    @PostInit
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
        CurrentTransaction tx = CurrentTransaction.get();
        if (tx != null) {
            // until it commits, the old password is good for a login everywhere else
            Set<String> own = started(tx);
            tx.onCommit(() -> {
                sessions.ifPresent(s -> {
                    for (String id : new String[] {userId, Sessions.ENROL + userId}) {
                        for (String key : s.list(id).keySet()) if (!own.contains(key)) s.remove(key);
                    }
                });
                refreshTokens.ifPresent(s -> s.revokeOthers(userId, own));
            });
        }
        forget(userId);
    }

    /** Told of each new session and refresh token, so that ending the others at the commit spares it. */
    void started(String key) {
        CurrentTransaction tx = CurrentTransaction.get();
        if (tx != null) started(tx).add(key);
    }

    private Set<String> started(CurrentTransaction tx) { return tx.part(this, Started.class, () -> new Started(new HashSet<>())).keys(); }

    /** What another server says: {@code =} and the id of a user, or {@code *} for all. */
    private void told(String who) {
        forgotten.incrementAndGet();
        if (who.startsWith("=")) {
            cache.remove(who.substring(1));
            guard.get().recheckSockets(who.substring(1));
        } else {
            cache.clear();
            Thread.ofVirtual().name("summer-recheck").start(() -> guard.get().recheckSockets());    // may be thousands: other events are waiting
        }
    }

    /** Call after changing a user, so that nothing goes on using what was read before, here or on another instance. */
    public void forget(String userId) {
        changed(userId);
        CurrentTransaction tx = CurrentTransaction.get();
        if (tx != null) tx.onCommit(() -> changed(userId));   // others were still reading the user as it was before
        others.send("=" + userId);
    }

    private void changed(String userId) {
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
        others.send("*");
    }

    void closeSockets(String userId) {
        guard.get().recheckSockets(userId);
        others.send("=" + userId);
    }
}
