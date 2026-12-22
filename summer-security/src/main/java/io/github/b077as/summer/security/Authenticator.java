package io.github.b077as.summer.security;

import io.github.b077as.summer.http.Request;

import java.util.Optional;

/**
 * Finds out who sent a request. Every component of this type is asked, lowest {@code @Order} first, and the first answer
 * wins. Return empty when the request carries nothing this one reads; throw {@code Unauthorized} when it carries a
 * credential that is wrong.
 * <p>
 * It runs only when something needs the caller, at most once per request, so a database lookup here is not repeated. A
 * route that is open and never asks does not run it, and so does not reject a wrong credential.
 */
@FunctionalInterface
public interface Authenticator {
    Optional<? extends User> authenticate(Request request) throws Exception;

    /**
     * Who the opening request of a socket or event stream stands for now. It is asked from time to time while that stays
     * open, and must not count as activity of the user: override it where {@link #authenticate} extends a lifetime.
     */
    default Optional<? extends User> recheck(Request request) throws Exception { return authenticate(request); }
}
