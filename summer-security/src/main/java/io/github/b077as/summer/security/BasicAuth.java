package io.github.b077as.summer.security;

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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * {@code @Use(BasicAuth.class)}: {@code Authorization: Basic}, checked against the {@link UserStore}. Use it over HTTPS only,
 * since every request carries the password.
 * <p>
 * Hashing a password on every request would be slow on purpose, so a login that was right is remembered for
 * {@code security.basic.cache} (5 minutes; 0 turns it off) under a keyed hash that only this process can make. The user is
 * still read on each request, and a changed password hash counts at once.
 * <p>
 * With {@link Totp}, a user who has a second factor (or has to have one) cannot use Basic at all: a browser would send the
 * same code again. The answer is that of a wrong password.
 */
@Component
@Order(-950)
@Use({Security.class, Https.class, Logins.class})
public class BasicAuth implements Authenticator, Filter {
    private static final int MAX_HEADER = 8192;
    private static final int REMEMBERED = 10_000;
    private static final int STRIPES = 256;

    private record Right(String stored, long until) { }

    private final Logins logins;
    private final UserStore users;
    private final Events events;
    private final Https https;
    private final Optional<Totp> totp;
    private final long cacheFor;
    private final CidrSet proxies;
    private final List<String> trustedOrigins;
    private final SecretKeySpec key;
    private final Map<String, Right> remembered = new ConcurrentHashMap<>();
    private final ReentrantLock[] stripes = new ReentrantLock[STRIPES];

    public BasicAuth(Logins logins, UserStore users, Events events, Https https, Optional<Totp> totp,
                     @Config("security.basic.cache") @Default("5m") Duration cache,
                     @Config("web.forwarded.trusted") @Default("") List<String> proxies,
                     @Config("security.trusted-origins") @Default("") List<String> trustedOrigins) {
        this.logins = logins;
        this.users = users;
        this.events = events;
        this.https = https;
        this.totp = totp;
        this.cacheFor = cache.toMillis();
        this.proxies = Web.proxies(proxies);
        this.trustedOrigins = List.copyOf(trustedOrigins);
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        this.key = new SecretKeySpec(random, "HmacSHA256");
        for (int i = 0; i < STRIPES; i++) stripes[i] = new ReentrantLock();
    }

    @Override public Optional<? extends User> authenticate(Request request) {
        String encoded = Web.authorization(request, "Basic");
        if (encoded == null) return Optional.empty();
        https.check(request);
        String pair = decode(encoded);
        int colon = pair.indexOf(':');
        if (colon < 0) throw new Unauthorized("not a Basic credential");
        String login = pair.substring(0, colon);
        String password = pair.substring(colon + 1);
        if (cacheFor == 0) return Optional.of(alone(logins.check(login, password, Web.address(request, proxies), null, "basic").user()));
        String id = mac(pair);
        User known = remembered(id, login);
        if (known != null) return Optional.of(alone(known));
        // one at a time for one credential: a burst of first requests must not look like a burst of guesses
        ReentrantLock lock = stripes[Math.floorMod(id.hashCode(), STRIPES)];
        lock.lock();
        try {
            known = remembered(id, login);
            if (known != null) return Optional.of(alone(known));
            String address = Web.address(request, proxies);
            Logins.Verified verified = logins.check(login, password, address, null, "basic");
            User user = alone(verified.user());
            if (remembered.size() >= REMEMBERED) remembered.clear();
            remembered.put(id, new Right(verified.hash(), System.currentTimeMillis() + cacheFor));
            Audit.publish(events, new SecurityEvent.LoggedIn(user.id(), "basic", address));
            return Optional.of(user);
        } finally {
            lock.unlock();
        }
    }

    /** The user, if a password alone is enough for them. */
    private User alone(User user) {
        if (totp.isPresent() && (totp.get().required() || totp.get().enrolled(user.id()))) {
            throw new Unauthorized("wrong login or password");
        }
        return user;
    }

    private User remembered(String id, String login) {
        Right right = remembered.get(id);
        if (right == null || System.currentTimeMillis() >= right.until) return null;
        User user = users.byLogin(login).orElse(null);
        return user != null && right.stored.equals(user.passwordHash()) ? user : null;
    }

    private static String decode(String encoded) {
        if (encoded.length() > MAX_HEADER) throw new Unauthorized("not a Basic credential");
        try {
            byte[] bytes = Base64.getDecoder().decode(encoded);
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (IllegalArgumentException | CharacterCodingException e) {
            throw new Unauthorized("not a Basic credential");
        }
    }

    private String mac(String pair) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return Base64.getEncoder().encodeToString(mac.doFinal(pair.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override public void filter(Exchange exchange, Next next) throws Exception {
        List<String> sent = exchange.request().headers().all("Authorization");
        if (sent.stream().anyMatch(v -> v.regionMatches(true, 0, "Basic ", 0, 6))) {
            Web.refuseOtherSites(exchange.request(), trustedOrigins);
        }
        next.proceed();
        if (exchange.response().status() == Status.UNAUTHORIZED.code()) {
            exchange.response().header("WWW-Authenticate", "Basic realm=\"login\", charset=\"UTF-8\"");
        }
    }
}
