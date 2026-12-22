package io.github.b077as.summer.security;

import java.util.Optional;

/**
 * Who each API key stands for: a user, or an account of its own for a program, with the roles and permissions that key is to
 * have. Keep {@code ApiKeys.generate().hash()}, never the key; delete it to revoke it.
 */
public interface ApiKeyStore {
    Optional<? extends User> byKeyHash(String hash);
}
