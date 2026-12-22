package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Order;
import io.github.b077as.summer.core.Provider;
import io.github.b077as.summer.core.Start;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.web.Client;
import io.github.b077as.summer.web.Filter;
import io.github.b077as.summer.web.Forbidden;
import io.github.b077as.summer.web.SetCookie;
import io.github.b077as.summer.web.Unauthorized;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Logins kept in a cookie. Ask for it as a component:
 *
 * <pre>{@code
 * @Post("/sign-in") @Public void signIn(Form form) {
 *     sessions.login(form.field("email").orElse(""), form.field("password").orElse(""));
 * }
 * }</pre>
 *
 * Every login gets a new cookie. A request that changes something, carries the cookie and comes from another web site is
 * refused, so there is no token to put in forms. {@link FormLogin} adds ready-made {@code /login} and {@code /logout}.
 */
@Component
@Order(-900)
@Use({Security.class, MemorySessionStore.class, MemoryLoginAttempts.class})
public class Sessions implements Authenticator, Filter {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final int USERS_CACHED = 10_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ScopedValue<Exchange> CURRENT = ScopedValue.newInstance();

    private record Cached(User user, long until) { }

    private final UserStore users;
    private final SessionStore store;
    private final Provider<SecurityGuard> guard;   // the guard asks us who is calling, so it is built after us
    private final long idle;
    private final long lifetime;
    private final boolean secureCookie;
    private final long cacheFor;
    private final List<String> trustedOrigins;
    private final LoginAttempts attempts;
    /** How long a check of a password has taken lately: every failure lasts this long. */
    private volatile long slowest;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final AtomicLong forgotten = new AtomicLong();
    private static final int MAX_LOGIN = 256;
    private static final long MAX_PADDING = 2_000_000_000L;

    /** Verified against when there is no such user, so that the answer takes as long. Nothing matches it. */
    private static final String DECOY = "$argon2id$v=19$m=19456,t=2,p=1$" + "A".repeat(22) + "$" + "A".repeat(43);

    public Sessions(UserStore users, SessionStore store, Provider<SecurityGuard> guard,
                    @Config("security.session.idle") @Default("30m") Duration idle,
                    @Config("security.session.lifetime") @Default("12h") Duration lifetime,
                    @Config("security.session.secure-cookie") @Default("true") boolean secureCookie,
                    @Config("security.users.cache") @Default("0s") Duration usersCache,
                    @Config("security.trusted-origins") @Default("") List<String> trustedOrigins,
                    LoginAttempts attempts) {
        this.users = users;
        this.store = store;
        this.guard = guard;
        this.idle = idle.toMillis();
        this.lifetime = lifetime.toMillis();
        this.secureCookie = secureCookie;
        this.cacheFor = usersCache.toMillis();
        this.trustedOrigins = List.copyOf(trustedOrigins);
        this.attempts = attempts;
    }

    @Start
    public void report() {
        // both kinds of hash once, aside: from the first login on, a failure takes as long as the slower one
        Thread.ofVirtual().name("summer-security-timing").start(() -> {
            long started = System.nanoTime();
            Passwords.verify("x", Passwords.bcrypt("y"));
            took((System.nanoTime() - started) / 2);
        });
        LOG.log(System.Logger.Level.INFO, "security: sessions; users are " + (cacheFor == 0 ? "read on each request that needs them"
                : "cached for " + Duration.ofMillis(cacheFor) + " on this instance"));
        if (!secureCookie) LOG.log(System.Logger.Level.WARNING, "security: the session cookie is sent over plain HTTP too (security.session.secure-cookie=false)");
    }

    private String cookieName() { return secureCookie ? "__Host-session" : "session"; }

    // ------------------------------------------------------------------ every request

    @Override public Optional<? extends User> authenticate(Request request) { return session(request, true); }

    @Override public Optional<? extends User> recheck(Request request) { return session(request, false); }

    private Optional<? extends User> session(Request request, boolean activity) {
        String token = cookie(request);
        if (token == null) return Optional.empty();
        String key = key(token);
        SessionStore.Session session = store.get(key);
        if (session == null) return Optional.empty();
        long now = System.currentTimeMillis();
        if (now - session.used() > idle || now - session.created() > lifetime) {
            store.remove(key);
            return Optional.empty();
        }
        // not on every request: a remote store would be written to each time
        if (activity && now - session.used() > idle / 20) store.touch(key, now);
        return user(session.userId());
    }

    private Optional<? extends User> user(String id) {
        if (cacheFor == 0) return users.byId(id);
        long now = System.currentTimeMillis();
        Cached cached = cache.get(id);
        if (cached != null && now < cached.until) return Optional.of(cached.user);
        long before = forgotten.get();
        Optional<? extends User> found = users.byId(id);
        if (found.isPresent()) {
            if (cache.size() >= USERS_CACHED) cache.clear();
            cache.put(id, new Cached(found.get(), now + cacheFor));
            if (forgotten.get() != before) cache.remove(id);   // forgotten while we were reading: what we read may be old
        }
        return found;
    }

    @Override public void filter(Exchange exchange, Next next) throws Exception {
        Request request = exchange.request();
        if (cookie(request) != null) refuseOtherSites(request);
        ScopedValue.where(CURRENT, exchange).<Void, Exception>call(() -> {
            next.proceed();
            return null;
        });
    }

    private void refuseOtherSites(Request request) {
        Method method = request.method();
        if (method == Method.GET || method == Method.HEAD || method == Method.OPTIONS) return;
        String origin = request.headers().first("Origin");
        if (origin != null && trustedOrigins.contains(origin)) return;
        String site = request.headers().first("Sec-Fetch-Site");
        boolean other;
        if (site != null) {   // set by the browser, and no page can forge it
            other = !site.equals("same-origin") && !site.equals("none");
        } else if (origin != null) {
            String host = request.headers().first("Host");
            int at = origin.indexOf("://");
            other = host == null || at < 0 || !origin.substring(at + 3).equalsIgnoreCase(host);
        } else {
            other = false;   // not a browser: there is no cookie jar to abuse
        }
        if (other) throw new Forbidden("request from another site");
    }

    // ------------------------------------------------------------------ logging in and out

    /** {@link #login(String, String, Client)} with the peer's address: behind a proxy, pass the {@code Client}. */
    public User login(String login, String password) {
        return login(login, password, null);
    }

    /**
     * Checks the password and starts a session on the current request. {@link Auth#user()} shows the user from the next
     * request on; this returns it. A wrong login and a wrong password are the same {@link Unauthorized}.
     *
     * @throws TooManyAttempts after too many failures
     */
    public User login(String login, String password, Client client) {
        Exchange exchange = current();
        refuseOtherSites(exchange.request());
        String address = network(client != null ? client.address()
                : exchange.request().remoteAddress() instanceof InetSocketAddress peer && peer.getAddress() != null
                        ? peer.getAddress().getHostAddress() : "");
        // nothing this long is a login or a password, and neither should be kept or hashed
        if (login.length() > MAX_LOGIN || password.length() > Passwords.MAX_PASSWORD) throw new Unauthorized("wrong login or password");
        String name = login.strip().toLowerCase(Locale.ROOT);
        long wait = attempts.attempt(name, address);
        if (wait > 0) {
            exchange.response().setHeader("Retry-After", Long.toString(wait));
            throw new TooManyAttempts(wait);
        }
        long started = System.nanoTime();
        User user = users.byLogin(login).orElse(null);
        String stored = user == null ? null : user.passwordHash();
        boolean right = Passwords.verify(password, stored != null ? stored : DECOY);
        took(System.nanoTime() - started);
        if (stored == null || !right) {
            pad(started);
            throw new Unauthorized("wrong login or password");
        }
        attempts.succeeded(name, address);
        if (Passwords.needsRehash(stored)) users.rehashed(user, Passwords.hash(password));
        start(user);
        return user;
    }

    private void took(long nanos) {
        // forgets slowly, so that one stall does not slow every failure from then on
        slowest = Math.min(MAX_PADDING, Math.max(nanos, slowest - slowest / 100));
    }

    /**
     * An unknown login is checked against an argon2id decoy, a known one against whatever it has, bcrypt included. Failures
     * all wait until the slower of the two would be done, so the time does not tell which logins exist.
     */
    private void pad(long started) {
        long left = started + slowest - System.nanoTime();
        if (left <= 0) return;
        try {
            Thread.sleep(Duration.ofNanos(left));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** An IPv6 client owns a whole /64, so that is what gets counted. */
    static String network(String address) {
        if (address.indexOf(':') < 0) return address;
        try {
            byte[] bytes = InetAddress.ofLiteral(address).getAddress();   // never asks the DNS
            return bytes.length == 16 ? HexFormat.of().formatHex(bytes, 0, 8) + "/64" : address;
        } catch (IllegalArgumentException odd) {
            return address;
        }
    }

    /** Starts a session for a user you have identified some other way, such as right after they signed up. */
    public void start(User user) {
        Exchange exchange = current();
        end(exchange.request());   // a cookie that existed before the login is worth nothing after it
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        long now = System.currentTimeMillis();
        store.put(key(token), new SessionStore.Session(user.id(), now, now));
        cache.remove(user.id());
        cookie(token).addTo(exchange.response());
    }

    /** Ends the session of the current request and closes the sockets opened with it. */
    public void logout() {
        Exchange exchange = current();
        refuseOtherSites(exchange.request());
        String userId = end(exchange.request());
        SetCookie expired = SetCookie.expired(cookieName());
        if (!secureCookie) expired.insecure();
        expired.addTo(exchange.response());
        if (userId != null) guard.get().recheckSockets(userId);
    }

    /** Ends every session of a user and closes their sockets: after a ban, or a changed password. */
    public void logoutAll(String userId) {
        store.removeAll(userId);
        forget(userId);
    }

    /** Call after changing a user, so that nothing goes on using what was read before. */
    public void forget(String userId) {
        forgotten.incrementAndGet();
        cache.remove(userId);
        guard.get().recheckSockets(userId);
    }

    private String end(Request request) {
        String token = cookie(request);
        if (token == null) return null;
        String key = key(token);
        SessionStore.Session session = store.get(key);
        store.remove(key);
        return session == null ? null : session.userId();
    }

    private static Exchange current() {
        if (!CURRENT.isBound()) throw new IllegalStateException("logging in and out happens while a request is handled");
        return CURRENT.get();
    }

    private SetCookie cookie(String token) {
        SetCookie cookie = SetCookie.of(cookieName(), token);
        return secureCookie ? cookie : cookie.insecure();
    }

    private String cookie(Request request) {
        String wanted = cookieName() + "=";
        for (String header : request.headers().all("Cookie")) {
            for (String pair : header.split(";")) {
                String p = pair.strip();
                if (p.startsWith(wanted)) return p.substring(wanted.length());
            }
        }
        return null;
    }

    private static String key(String token) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
