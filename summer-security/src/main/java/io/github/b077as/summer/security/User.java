package io.github.b077as.summer.security;

import io.github.b077as.json.annotation.JsonIgnore;

import java.util.Set;

/** Whoever is calling. An application's own account type implements this. */
public interface User {
    String id();

    default Set<String> roles() { return Set.of(); }

    default Set<String> permissions() { return Set.of(); }

    /** What {@link Passwords#hash} returned, for users who log in with a password; null for the others. */
    @JsonIgnore
    default String passwordHash() { return null; }

    /** A user that is only an id and roles. */
    static User of(String id, String... roles) {
        record Simple(String id, Set<String> roles) implements User { }
        return new Simple(java.util.Objects.requireNonNull(id), Set.of(roles));
    }
}
