package io.github.b077as.summer.security;

/**
 * Refresh tokens: one entry for each login, holding the hash of the only token of it that still works. The default keeps
 * them in memory; {@link JdbcStores} in a database.
 */
public interface RefreshStore {
    void create(String login, String userId, String hash, long expires);

    /**
     * Swaps {@code hash} for {@code next}, in one atomic step, when the login exists, holds {@code hash} and has not
     * expired. The user id when it did, else null.
     */
    String rotate(String login, String hash, String next, long now);

    /** Ends a login. Its user id if it was still running, else null. */
    String revoke(String login, long now);

    void revokeAll(String userId);

    /** Ends everybody's. */
    void clear();
}
