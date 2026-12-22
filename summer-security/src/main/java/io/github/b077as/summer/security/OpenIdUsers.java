package io.github.b077as.summer.security;

import java.util.Map;
import java.util.Optional;

/**
 * Which of your users has just logged in at the provider, given the verified claims of the ID token: find them, or create
 * them on first login. Empty refuses the login. Your {@link UserStore#byId} has to find the returned id from then on.
 * <p>
 * Tell people apart by {@code iss} and {@code sub} together. An e-mail address can change hands at a provider, and one
 * that is not {@code email_verified} may be anybody's.
 */
public interface OpenIdUsers {
    Optional<? extends User> byIdentity(Map<String, Object> claims);
}
