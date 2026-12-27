package io.github.b077as.summer.security;

import java.util.Map;

/**
 * Where sessions live. The default keeps them in memory: a restart logs everyone out, and a second instance does not know
 * them. {@code security.store=database} or {@code redis} keeps them where all instances share them, or implement this yourself. A key is the hash
 * of a cookie, so what is stored opens nothing.
 */
public interface SessionStore {
    /**
     * @param userId  whose session it is
     * @param created when the login happened, in epoch milliseconds
     * @param used    when it was last used
     * @param version the user's, as {@link #changed} left it; a store used by one instance only leaves it 0
     * @param remembered the user asked to stay logged in: it lasts {@code security.session.remember}, idle or not
     */
    record Session(String userId, long created, long used, long version, boolean remembered) {
        public Session(String userId, long created, long used) { this(userId, created, used, 0, false); }
    }

    void put(String key, Session session);

    /** Null when there is none. It is asked on every authenticated request, so keep it to one lookup. */
    Session get(String key);

    /**
     * Notes that a session was used. It must change an existing session only: one removed a moment ago by a logout on
     * another thread must not come back.
     */
    void touch(String key, long used);

    void remove(String key);

    void removeAll(String userId);

    /** The sessions of one user, by key. */
    Map<String, Session> list(String userId);

    /** Ends everybody's. */
    void clear();

    /**
     * The application changed this user. A shared store gives {@link #get} a new {@code version} for them from now on,
     * which is how the other instances learn that what they cached is old.
     */
    default void changed(String userId) { }
}
