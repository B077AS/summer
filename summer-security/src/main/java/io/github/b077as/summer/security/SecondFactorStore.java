package io.github.b077as.summer.security;

import java.util.Optional;
import java.util.Set;

/**
 * Where second factors are kept, one for each user at most. {@code security.store=database} has one; an application with its own
 * database writes this. There is none in memory: a restart would quietly turn everybody's second factor off.
 */
public interface SecondFactorStore {
    /**
     * @param secret    encrypted: nothing here can read it
     * @param confirmed false until a first code has proved that the user has the secret
     * @param step      the newest time step a code was accepted for
     * @param recovery  hashes of the recovery codes not used yet
     */
    record Factor(String secret, boolean confirmed, long step, Set<String> recovery) { }

    Optional<Factor> get(String userId);

    /** Replaces whatever the user had. */
    void put(String userId, Factor factor);

    void remove(String userId);

    /**
     * Moves the step forward, <b>atomically</b>: true only if {@code step} is newer than the stored one, so that a code
     * works once however many requests bring it.
     */
    boolean use(String userId, long step);

    /** Removes one recovery code, <b>atomically</b>: true for one caller only. */
    boolean spend(String userId, String hash);
}
