package io.github.b077as.summer.security;

import java.util.Optional;

/** The password resets that are under way, one for each user at most. In memory unless {@code security.store} is {@code database} or {@code redis}. */
public interface ResetStore {
    /** Replaces the user's earlier one. {@code hash} is of the token: the token itself is never stored. */
    void put(String userId, String hash, long expires);

    /** Whose it is, if it is there and {@code now} is before its end. */
    Optional<String> find(String hash, long now);

    /** Removes it, <b>atomically</b>: true for one caller only. */
    boolean take(String hash);
}
