package io.github.b077as.summer.security;

/**
 * Where sessions live. The default keeps them in memory: a restart logs everyone out, and a second instance does not know
 * them. Implement this to keep them elsewhere, such as a database that all instances share. A key is the hash of a
 * cookie, so what is stored opens nothing.
 */
public interface SessionStore {
    /**
     * @param userId  whose session it is
     * @param created when the login happened, in epoch milliseconds
     * @param used    when it was last used
     */
    record Session(String userId, long created, long used) { }

    void put(String key, Session session);

    /** Null when there is none. */
    Session get(String key);

    /**
     * Notes that a session was used. It must change an existing session only: one removed a moment ago by a logout on
     * another thread must not come back.
     */
    void touch(String key, long used);

    void remove(String key);

    void removeAll(String userId);
}
