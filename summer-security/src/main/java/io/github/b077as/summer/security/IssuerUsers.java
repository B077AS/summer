package io.github.b077as.summer.security;

import java.util.Map;
import java.util.Optional;

/**
 * Which user of yours a token from the trusted issuer stands for, given its verified claims. Without one, the user is the
 * token's {@code sub}, with its scopes as permissions.
 */
public interface IssuerUsers {
    Optional<? extends User> byClaims(Map<String, Object> claims);
}
