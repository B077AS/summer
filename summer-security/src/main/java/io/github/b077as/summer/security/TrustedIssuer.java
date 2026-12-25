package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.http.CidrSet;
import io.github.b077as.summer.core.Order;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.Filter;
import io.github.b077as.summer.web.Unauthorized;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * {@code @Use(TrustedIssuer.class)}: accept access tokens that somebody else issues, such as Keycloak, Auth0 or a company
 * login server. Two settings:
 *
 * <pre>
 * security.issuer.url=https://login.example.com/realms/shop
 * security.issuer.audience=shop-api
 * </pre>
 *
 * The signing keys are found through the issuer's discovery document, or read from {@code security.issuer.jwks}. The
 * audience is required, so that a token meant for another service of the same issuer is not accepted here. Scopes become
 * permissions for {@code @Can}; {@code security.issuer.roles-claim} (such as {@code realm_access.roles}) names where roles
 * are; an {@link IssuerUsers} component maps the claims to your own users instead.
 */
@Component
@Order(-950)
@Use({Security.class, Https.class})
public class TrustedIssuer implements Authenticator, Filter {
    private static final Set<String> OTHER_KINDS = Set.of("id", "refresh", "logout");

    private final Https https;
    private final Optional<IssuerUsers> users;
    private final String issuer;
    private final String audience;
    private final Set<String> algorithms;
    private final String rolesClaim;
    private final KeySet keys;

    private final Events events;
    private final CidrSet proxies;

    public TrustedIssuer(Https https, Optional<IssuerUsers> users, Events events,
                         @Config("web.forwarded.trusted") @Default("") List<String> proxies,
                         @Config("security.issuer.url") @Default("") String issuer,
                         @Config("security.issuer.audience") @Default("") String audience,
                         @Config("security.issuer.jwks") @Default("") String jwks,
                         @Config("security.issuer.algorithms") @Default("RS256,ES256,EdDSA") List<String> algorithms,
                         @Config("security.issuer.roles-claim") @Default("") String rolesClaim,
                         @Config("security.issuer.refresh") @Default("10m") Duration refresh,
                         @Config("security.issuer.pause") @Default("30s") Duration pause,
                         @Config("security.issuer.max-stale") @Default("24h") Duration maxStale,
                         @Config("security.require-https") @Default("true") boolean requireHttps) {
        if (issuer.isEmpty() || audience.isEmpty()) {
            throw new IllegalArgumentException("TrustedIssuer needs security.issuer.url and security.issuer.audience");
        }
        this.https = https;
        this.users = users;
        this.events = events;
        this.proxies = Web.proxies(proxies);
        this.issuer = issuer;
        this.audience = audience;
        this.algorithms = Set.copyOf(algorithms);
        if (!Set.of("RS256", "ES256", "EdDSA").containsAll(this.algorithms)) {
            throw new IllegalArgumentException("security.issuer.algorithms is some of RS256, ES256 and EdDSA");
        }
        this.rolesClaim = rolesClaim;
        this.keys = new KeySet(issuer, jwks, !requireHttps, refresh, pause, maxStale);
    }

    @Override public Optional<? extends User> authenticate(Request request) throws Exception {
        String token = Web.authorization(request, "Bearer");
        // a token of another issuer is another Authenticator's business
        if (token == null || !issuer.equals(Jose.claimedIssuer(token))) return Optional.empty();
        https.check(request);
        try {
            return verified(token);
        } catch (Unauthorized refused) {
            Audit.publish(events, new SecurityEvent.LoginFailed("", "issuer", Web.address(request, proxies)));
            throw refused;
        }
    }

    private Optional<? extends User> verified(String token) throws Exception {
        String[] parts = Jose.parts(token);
        Map<String, Object> header = Jose.object(parts[0]);
        Object type = header.get("typ");
        if (!(header.get("alg") instanceof String algorithm) || !algorithms.contains(algorithm) || header.containsKey("crit")
                || type != null && !"at+jwt".equals(type) && !"JWT".equals(type)) {
            throw Jose.invalid();
        }
        Object id = header.get("kid");
        if (id != null && !(id instanceof String)) throw Jose.invalid();
        // jku, x5u and jwk in the header are never looked at: where keys come from is configuration
        boolean signed = keys.find((String) id, algorithm).stream()
                .anyMatch(k -> Jose.verifies(algorithm, k.key(), parts[0] + "." + parts[1], parts[2]));
        if (!signed) throw Jose.invalid();
        Map<String, Object> claims = Jose.object(parts[1]);
        // signed by the same key and, with one registration for a web app and its API, for the same audience: but what says it
        // is an ID, refresh or logout token was never meant to open anything here
        if (claims.containsKey("at_hash") || claims.containsKey("c_hash") || claims.containsKey("events")
                || claims.get("typ") instanceof String kind && OTHER_KINDS.contains(kind.toLowerCase(Locale.ROOT))) {
            throw Jose.invalid();
        }
        // some mark an ID token with nothing but the nonce of the login; an access token that has one says what it is for
        if (claims.containsKey("nonce") && !"at+jwt".equals(type) && !claims.containsKey("typ") && !claims.containsKey("scope")
                && !claims.containsKey("scp")) {
            throw Jose.invalid();
        }
        String subject = Jose.subject(claims, issuer, audience, System.currentTimeMillis() / 1000);
        if (users.isPresent()) return users.get().byClaims(Map.copyOf(claims.entrySet().stream()
                .filter(e -> e.getValue() != null).collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue))));
        return Optional.of(user(subject, claims));
    }

    private User user(String subject, Map<String, Object> claims) {
        Set<String> permissions = new LinkedHashSet<>();
        for (String claim : new String[]{"scope", "scp"}) permissions.addAll(strings(claims.get(claim)));
        Object at = claims.get(rolesClaim);   // the name itself may have dots: https://shop.example/roles
        if (at == null) {
            at = claims;
            for (String step : rolesClaim.isEmpty() ? new String[0] : rolesClaim.split("\\.")) {
                at = at instanceof Map<?, ?> map ? map.get(step) : null;
            }
        }
        Set<String> roles = rolesClaim.isEmpty() ? Set.of() : Set.copyOf(strings(at));
        Set<String> scopes = Set.copyOf(permissions);
        return new User() {
            @Override public String id() { return subject; }
            @Override public Set<String> roles() { return roles; }
            @Override public Set<String> permissions() { return scopes; }
        };
    }

    /** A list of strings, or one string of names with spaces between. */
    private static List<String> strings(Object value) {
        if (value instanceof String s) return s.isBlank() ? List.of() : List.of(s.strip().split("\\s+"));
        return value instanceof List<?> list ? list.stream().filter(String.class::isInstance).map(String.class::cast).toList() : List.of();
    }

    @Override public void filter(Exchange exchange, Next next) throws Exception {
        next.proceed();
        if (exchange.response().status() == Status.UNAUTHORIZED.code()) exchange.response().setHeader("WWW-Authenticate", "Bearer");
    }
}
