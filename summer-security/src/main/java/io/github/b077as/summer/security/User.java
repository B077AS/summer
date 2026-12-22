package io.github.b077as.summer.security;

import io.github.b077as.summer.web.PasswordHolder;

import java.util.Set;

/**
 * Whoever is calling. An application's own account type implements this. Keep the hash in a field or record component
 * called {@code passwordHash}: that name is left out of the JSON Summer writes, another one is not.
 */
public interface User extends PasswordHolder {
    String id();

    default Set<String> roles() { return Set.of(); }

    default Set<String> permissions() { return Set.of(); }

    /** A user that is only an id and roles. */
    static User of(String id, String... roles) {
        record Simple(String id, Set<String> roles) implements User { }
        return new Simple(java.util.Objects.requireNonNull(id), Set.of(roles));
    }
}
