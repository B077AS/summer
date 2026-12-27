package io.github.b077as.summer.security;

import java.util.Set;

/**
 * Refresh tokens: one entry for each login, holding the hash of the only token of it that still works. The default keeps
 * them in memory; {@code security.store} can be {@code database} or {@code redis}.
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

    /**
     * As {@link #revokeAll}, but sparing these logins of the user. A store that does not say how ends them too: nobody then stays logged
     * in who should not.
     */
    default void revokeOthers(String userId, Set<String> logins) { revokeAll(userId); }

    /** Ends everybody's. */
    void clear();
}
