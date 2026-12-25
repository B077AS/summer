package io.github.b077as.summer.security;

import io.github.b077as.json.annotation.JsonProperty;
import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Order;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.CidrSet;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.Filter;
import io.github.b077as.summer.web.Unauthorized;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * {@code @Use(Tokens.class)}: {@code Authorization: Bearer} with a signed access token, and refresh tokens to get the next
 * one. {@link TokenLogin} adds the endpoints.
 * <p>
 * An access token works until it expires ({@code security.jwt.access-lifetime}, 5 minutes) and is checked without any
 * store; it holds the user's id, so roles are read fresh and a user the {@link UserStore} no longer returns is out at once.
 * Logging out ends the refresh token, which works once: using it gives a new one, and using an old one ends that login,
 * since somebody has a copy.
 */
@Component
@Order(-950)
@Use({Security.class, Https.class, Users.class, Logins.class, Stores.OfRefreshTokens.class})
public class Tokens implements Authenticator, Filter {
    private static final Pattern REFRESH = Pattern.compile("([A-Za-z0-9_-]{22})\\.([A-Za-z0-9_-]{43})");

    /** What a login answers, named as in OAuth. {@code expiresIn} is in seconds. */
    public record Issued(@JsonProperty("access_token") String accessToken, @JsonProperty("token_type") String tokenType,
                         @JsonProperty("expires_in") long expiresIn, @JsonProperty("refresh_token") String refreshToken) {
        @Override public String toString() { return "Issued[hidden]"; }
    }

    private final Users users;
    private final Logins logins;
    private final RefreshStore store;
    private final Events events;
    private final Https https;
    private final Jwt jwt;
    private final long accessSeconds;
    private final long refreshMillis;
    private final CidrSet proxies;
    private final Optional<Totp> totp;

    public Tokens(Users users, Logins logins, RefreshStore store, Events events, Https https,
                  @Config("security.jwt.algorithm") @Default("HS256") String algorithm,
                  @Config("security.jwt.secret") @Default("") String secret,
                  @Config("security.jwt.private-key") @Default("") String privateKey,
                  @Config("security.jwt.public-key") @Default("") String publicKey,
                  @Config("security.jwt.issuer") @Default("summer") String issuer,
                  @Config("security.jwt.audience") @Default("") String audience,
                  @Config("security.jwt.access-lifetime") @Default("5m") Duration accessLifetime,
                  @Config("security.jwt.refresh-lifetime") @Default("30d") Duration refreshLifetime,
                  @Config("web.forwarded.trusted") @Default("") List<String> proxies, Optional<Totp> totp) {
        this.totp = totp;
        this.users = users;
        this.logins = logins;
        this.store = store;
        this.events = events;
        this.https = https;
        this.jwt = new Jwt(algorithm, secret, privateKey, publicKey, issuer, audience);
        this.accessSeconds = accessLifetime.toSeconds();
        this.refreshMillis = refreshLifetime.toMillis();
        this.proxies = Web.proxies(proxies);
        if (accessSeconds < 1 || refreshMillis < 1) throw new IllegalArgumentException("token lifetimes are positive times");
    }

    // ------------------------------------------------------------------ every request

    @Override public Optional<? extends User> authenticate(Request request) {
        String token = Web.authorization(request, "Bearer");
        // something else's opaque token is another Authenticator's business
        if (token == null || token.indexOf('.') < 0 || jwt.foreign(token)) return Optional.empty();
        https.check(request);
        String subject;
        try {
            subject = jwt.subject(token, System.currentTimeMillis() / 1000);
        } catch (Unauthorized refused) {
            Audit.publish(events, new SecurityEvent.LoginFailed("", "token", Web.address(request, proxies)));
            throw refused;
        }
        return users.byId(subject);
    }

    @Override public void filter(Exchange exchange, Next next) throws Exception {
        next.proceed();
        if (exchange.response().status() == Status.UNAUTHORIZED.code()) exchange.response().setHeader("WWW-Authenticate", "Bearer");
    }

    // ------------------------------------------------------------------ issuing

    /** Checks the password and issues tokens, with the limits of every other login. */
    public Issued login(String login, String password, Request request) {
        return login(login, password, null, request);
    }

    /** As the other; {@code code} is that of the second factor, for a user who has one. */
    public Issued login(String login, String password, String code, Request request) {
        https.check(request);
        String address = Web.address(request, proxies);
        Logins.Verified verified = logins.check(login, password, address, null, "token");
        User user = verified.user();
        boolean coded = totp.isPresent() && secondFactor(totp.get(), user, code, address);
        Issued issued = issue(user);
        // nor may a second factor have been set up meanwhile: that ended every other login, and would have missed this one
        if (!logins.still(verified) || totp.isPresent() && !coded && totp.get().enrolled(user.id())) {
            store.revoke(issued.refreshToken().substring(0, issued.refreshToken().indexOf('.')), System.currentTimeMillis());
            throw new Unauthorized("wrong login or password");
        }
        Audit.publish(events, new SecurityEvent.LoggedIn(user.id(), "token", address));
        return issued;
    }

    /** Whether there was one to check. */
    private boolean secondFactor(Totp second, User user, String code, String address) {
        if (!second.enrolled(user.id())) {
            if (second.required()) throw new Unauthorized("set up a second factor first");
            return false;
        }
        if (code == null || code.isEmpty()) throw new Unauthorized("a code is required");
        if (!second.verify(user.id(), code)) {
            Audit.publish(events, new SecurityEvent.LoginFailed(Audit.clean(user.id()), "code", address));
            throw new Unauthorized("wrong code");
        }
        return true;
    }

    /** Tokens for a user you have identified some other way. */
    public Issued issue(User user) {
        String login = Secrets.random(16);
        String secret = Secrets.random(32);
        Issued issued = issued(user.id(), login + "." + secret);
        users.started(login);
        store.create(login, user.id(), Secrets.sha256(secret), System.currentTimeMillis() + refreshMillis);
        return issued;
    }

    /** The next pair of tokens. The one given stops working. */
    public Issued refresh(String refreshToken) {
        var parts = REFRESH.matcher(refreshToken);
        if (!parts.matches()) throw new Unauthorized("invalid refresh token");
        String login = parts.group(1);
        String next = Secrets.random(32);
        long now = System.currentTimeMillis();
        String userId = store.rotate(login, Secrets.sha256(parts.group(2)), Secrets.sha256(next), now);
        if (userId == null) {
            String owner = store.revoke(login, now);
            if (owner != null) {
                Audit.publish(events, new SecurityEvent.TokenReused(owner));
                users.closeSockets(owner);
            }
            if (owner == null) Audit.publish(events, new SecurityEvent.LoginFailed("", "refresh", ""));
            throw new Unauthorized("invalid refresh token");
        }
        if (users.byId(userId).isEmpty()) {
            store.revoke(login, now);
            throw new Unauthorized("invalid refresh token");
        }
        return issued(userId, login + "." + next);
    }

    /** Logs out: ends the refresh token. An access token already issued lasts until it expires. */
    public void revoke(String refreshToken) {
        var parts = REFRESH.matcher(refreshToken);
        if (!parts.matches()) return;
        String owner = store.revoke(parts.group(1), System.currentTimeMillis());
        if (owner != null) Audit.publish(events, new SecurityEvent.LoggedOut(owner));
    }

    private Issued issued(String userId, String refreshToken) {
        long now = System.currentTimeMillis() / 1000;
        return new Issued(jwt.sign(userId, Secrets.random(16), now, now + accessSeconds), "Bearer", accessSeconds, refreshToken);
    }
}
