package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Order;
import io.github.b077as.summer.core.PostInit;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.CidrSet;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.web.Client;
import io.github.b077as.summer.web.CurrentSite;
import io.github.b077as.summer.web.Filter;
import io.github.b077as.summer.web.SetCookie;
import io.github.b077as.summer.web.Unauthorized;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.List;
import java.util.Optional;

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
@Use({Security.class, Https.class, Users.class, Logins.class, Stores.OfSessions.class})
public class Sessions implements Authenticator, Filter {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final ScopedValue<Exchange> CURRENT = ScopedValue.newInstance();

    private static final Duration DEVICE_KEPT = Duration.ofDays(90);

    private final Users users;
    private final Logins logins;
    private final SessionStore store;
    private final Events events;
    private final long idle;
    private final long lifetime;
    private final long remember;
    private final boolean secureCookie;
    private final CidrSet proxies;
    private final List<String> trustedOrigins;
    private final Https https;
    private final Optional<Totp> totp;

    /** In front of the user id of a session that may only enrol a second factor. No user id starts with a control character. */
    static final String ENROL = "\u0001enrol:";
    private static final Duration DEVICE_COOKIE_LOGIN = Duration.ofMinutes(5);

    public Sessions(Users users, Logins logins, SessionStore store, Events events, Https https, Optional<Totp> totp,
                    @Config("security.session.idle") @Default("30m") Duration idle,
                    @Config("security.session.lifetime") @Default("12h") Duration lifetime,
                    @Config("security.session.remember") @Default("30d") Duration remember,
                    @Config("security.session.secure-cookie") @Default("true") boolean secureCookie,
                    @Config("web.forwarded.trusted") @Default("") List<String> proxies,
                    @Config("security.trusted-origins") @Default("") List<String> trustedOrigins) {
        this.users = users;
        this.logins = logins;
        this.store = store;
        this.events = events;
        this.https = https;
        this.totp = totp;
        this.idle = idle.toMillis();
        this.lifetime = lifetime.toMillis();
        this.remember = remember.toMillis();
        this.secureCookie = secureCookie;
        this.proxies = Web.proxies(proxies);
        this.trustedOrigins = List.copyOf(trustedOrigins);
    }

    @PostInit
    public void report() {
        if (!secureCookie) LOG.log(System.Logger.Level.WARNING, "security: the session cookie is sent over plain HTTP too (security.session.secure-cookie=false)");
    }

    /** Each site has its own cookie: a browser sends those of one host to all of its ports. */
    private String cookieName() {
        String site = CurrentSite.current();
        String name = secureCookie ? "__Host-session" : "session";
        return site.isEmpty() ? name : name + "-" + site;
    }

    /** What a session is stored under. The site is part of it, so a cookie moved to another site's name opens nothing. */
    private static String key(String token) {
        String site = CurrentSite.current();
        // no token of ours has a space: on the main site, "blog x" must not pass for the blog's x
        return Secrets.sha256(site.isEmpty() && token.indexOf(' ') < 0 ? token : site + " " + token);
    }

    // ------------------------------------------------------------------ every request

    @Override public Optional<? extends User> authenticate(Request request) { return session(request, true); }

    @Override public Optional<? extends User> recheck(Request request) { return session(request, false); }

    private Optional<? extends User> session(Request request, boolean activity) {
        String token = cookie(request, cookieName());
        if (token == null) return Optional.empty();
        https.check(request);
        String key = key(token);
        SessionStore.Session session = store.get(key);
        if (session == null) return Optional.empty();
        long now = System.currentTimeMillis();
        if (over(session, now)) {
            store.remove(key);
            return Optional.empty();
        }
        // not on every request: a remote store would be written to each time
        if (activity && now - session.used() > idle / 20) store.touch(key, now);
        if (session.userId().startsWith(ENROL)) {
            // somebody who has to enrol a second factor is nobody anywhere else
            boolean enrolling = totp.isPresent() && totp.get().enrolPath(request.rawPath());
            return enrolling ? users.byId(session.userId().substring(ENROL.length())) : Optional.empty();
        }
        return users.byId(session.userId(), session.version());
    }

    private boolean over(SessionStore.Session session, long now) {
        return session.remembered() ? now - session.created() > remember
                : now - session.used() > idle || now - session.created() > lifetime;
    }

    @Override public void filter(Exchange exchange, Next next) throws Exception {
        Request request = exchange.request();
        if (cookie(request, cookieName()) != null) Web.refuseOtherSites(request, trustedOrigins);
        ScopedValue.where(CURRENT, exchange).<Void, Exception>call(() -> {
            next.proceed();
            return null;
        });
    }

    // ------------------------------------------------------------------ logging in and out

    /** {@link #login(String, String, Client)}, taking the address from the request (and a trusted proxy's word for it). */
    public User login(String login, String password) {
        return login(login, password, null);
    }

    /**
     * Checks the password and starts a session on the current request. {@link Auth#user()} shows the user from the next
     * request on; this returns it. A wrong login and a wrong password are the same {@link Unauthorized}.
     *
     * @throws TooManyAttempts after too many failures
     * @throws SecondFactorRequired the password was right: finish with {@link #loginCode}
     */
    public User login(String login, String password, Client client) {
        return login(login, password, client, false);
    }

    /**
     * As the others; with {@code stay} the session survives closing the browser and is not ended by being idle, for
     * {@code security.session.remember} (30 days; 0 turns it off). Logging out ends it like any other. For something
     * that matters, such as changing a password, ask for the password again.
     */
    public User login(String login, String password, Client client, boolean stay) {
        Exchange exchange = current();
        https.check(exchange.request());
        Web.refuseOtherSites(exchange.request(), trustedOrigins);
        String address = client != null ? client.address() : Web.address(exchange.request(), proxies);
        String device = cookie(exchange.request(), deviceName());
        if (device == null) device = Secrets.random(32);
        Logins.Verified verified = logins.check(login, password, address, Secrets.sha256(device), "password");
        User user = verified.user();
        SetCookie known = SetCookie.of(deviceName(), device).maxAge(DEVICE_KEPT);
        if (!secureCookie) known.insecure();
        if (totp.isPresent() && totp.get().enrolled(user.id())) {
            known.addTo(exchange.response());
            SetCookie half = SetCookie.of(pendingName(), totp.get().pending(user, stay)).maxAge(DEVICE_COOKIE_LOGIN);
            if (!secureCookie) half.insecure();
            half.addTo(exchange.response());
            throw new SecondFactorRequired();
        }
        start(user, stay, "password", verified, false);
        known.addTo(exchange.response());
        return user;
    }

    /**
     * The second half of a login: a code of the authenticator app, or a recovery code, from the browser that sent the right
     * password in the last five minutes.
     *
     * @throws TooManyAttempts after too many wrong codes
     */
    public User loginCode(String code, Client client) {
        Exchange exchange = current();
        https.check(exchange.request());
        Web.refuseOtherSites(exchange.request(), trustedOrigins);
        String address = client != null ? client.address() : Web.address(exchange.request(), proxies);
        Totp second = totp.orElseThrow(() -> new Unauthorized("login required"));
        Totp.Pending pending = second.pending(cookie(exchange.request(), pendingName()));
        if (pending == null) throw new Unauthorized("enter the password again");
        if (!second.verify(pending.user().id(), code)) {
            Audit.publish(events, new SecurityEvent.LoginFailed(Audit.clean(pending.user().id()), "code", address));
            throw new Unauthorized("wrong code");
        }
        SetCookie used = SetCookie.expired(pendingName());
        if (!secureCookie) used.insecure();
        used.addTo(exchange.response());
        start(pending.user(), pending.stay(), "password", new Logins.Verified(pending.user(), pending.user().passwordHash(), null), true);
        return pending.user();
    }

    /** Where a browser that has just logged in has to go to enrol, or null. */
    String enrolPage(User user) {
        return mustEnrol(user.id()) ? totp.orElseThrow().enrolPage() : null;
    }

    private boolean mustEnrol(String userId) {
        return totp.isPresent() && totp.get().required() && !totp.get().enrolled(userId);
    }

    /** After the second factor was set up or removed: every other login of this user ends, this one starts anew. */
    void credentialsChanged(String userId) {
        Exchange exchange = current();
        String token = cookie(exchange.request(), cookieName());
        SessionStore.Session here = token == null ? null : store.get(key(token));
        users.logoutAll(userId);
        if (here == null || !here.userId().equals(userId) && !here.userId().equals(ENROL + userId)) return;
        users.byId(userId).ifPresent(user -> start(user, here.remembered()));
    }

    /** The client of the current request, as the limits count it. */
    String address() { return Web.address(current().request(), proxies); }

    /** Starts a session for a user you have identified some other way, such as right after they signed up. */
    public void start(User user) {
        start(user, false);
    }

    /** As {@link #start(User)}; {@code stay} as in {@link #login(String, String, Client, boolean)}. */
    public void start(User user, boolean stay) {
        start(user, stay, "password");
    }

    void start(User user, boolean stay, String method) { start(user, stay, method, null, false); }

    /**
     * @param verified the password this login rests on, or null when it does not
     * @param coded    whether a second factor was asked for too
     */
    private void start(User user, boolean stay, String method, Logins.Verified verified, boolean coded) {
        boolean enrolOnly = method.equals("password") && mustEnrol(user.id());
        boolean remembered = stay && remember > 0 && !enrolOnly;
        Exchange exchange = current();
        end(exchange.request());   // a cookie that existed before the login is worth nothing after it
        String token = Secrets.random(32);
        long now = System.currentTimeMillis();
        users.started(key(token));
        store.put(key(token), new SessionStore.Session((enrolOnly ? ENROL : "") + user.id(), now, now, 0, remembered));
        // nor may a second factor have been set up meanwhile: that ended every other login, and would have missed this one
        if (verified != null && (!logins.still(verified) || !coded && totp.isPresent() && totp.get().enrolled(user.id()))) {
            store.remove(key(token));
            throw new Unauthorized("wrong login or password");
        }
        SetCookie issued = cookie(token);
        if (remembered) issued.maxAge(Duration.ofMillis(remember));
        issued.addTo(exchange.response());
        users.closeSockets(user.id());   // a session this login pushed out takes its sockets with it
        Audit.publish(events, new SecurityEvent.LoggedIn(user.id(), method, Web.address(exchange.request(), proxies)));
    }

    /** Ends the session of the current request and closes the sockets opened with it. */
    public void logout() {
        Exchange exchange = current();
        Web.refuseOtherSites(exchange.request(), trustedOrigins);
        String userId = end(exchange.request());
        SetCookie expired = SetCookie.expired(cookieName());
        if (!secureCookie) expired.insecure();
        expired.addTo(exchange.response());
        // what the browser kept of the pages just seen goes too
        exchange.response().setHeader("Clear-Site-Data", "\"cache\", \"storage\"");
        if (userId != null) {
            users.closeSockets(userId);
            Audit.publish(events, new SecurityEvent.LoggedOut(userId));
        }
    }

    /** One login of the current user. {@code id} ends it with {@link #end}; it is not the cookie and opens nothing. */
    public record Active(String id, Instant created, Instant used, boolean remembered, boolean current) { }

    /** Where the current user is logged in, newest first. */
    public List<Active> list() {
        Exchange exchange = current();
        String own = key(Objects.requireNonNullElse(cookie(exchange.request(), cookieName()), ""));
        SessionStore.Session here = mine(exchange.request());
        long now = System.currentTimeMillis();
        return store.list(here.userId()).entrySet().stream()
                .filter(e -> !over(e.getValue(), now))   // stores keep them for a while
                .sorted(Comparator.comparingLong((Map.Entry<String, SessionStore.Session> e) -> e.getValue().created()).reversed())
                .map(e -> new Active(e.getKey(), Instant.ofEpochMilli(e.getValue().created()), Instant.ofEpochMilli(e.getValue().used()),
                        e.getValue().remembered(), e.getKey().equals(own)))
                .toList();
    }

    /** Ends one of the current user's sessions, by the id {@link #list} gave. False when there is no such one of theirs. */
    public boolean end(String id) {
        Exchange exchange = current();
        Web.refuseOtherSites(exchange.request(), trustedOrigins);
        String userId = mine(exchange.request()).userId();
        SessionStore.Session other = store.get(id);
        if (other == null || !other.userId().equals(userId)) return false;
        store.remove(id);
        users.closeSockets(userId);
        Audit.publish(events, new SecurityEvent.LoggedOut(userId));
        return true;
    }

    /** Ends every other session and refresh token of the current user: call after they changed their password. */
    public void logoutOthers() {
        Exchange exchange = current();
        Web.refuseOtherSites(exchange.request(), trustedOrigins);
        SessionStore.Session here = mine(exchange.request());
        User user = users.byId(here.userId()).orElseThrow(() -> new Unauthorized("login required"));
        users.logoutAll(user.id());
        start(user, here.remembered());
    }

    /**
     * Whether this is the current user's password, asked again before changing it or an e-mail address. Guessing is
     * limited as for a login.
     *
     * @throws TooManyAttempts after too many wrong ones
     */
    public boolean confirmPassword(String password) {
        Exchange exchange = current();
        Web.refuseOtherSites(exchange.request(), trustedOrigins);
        User user = users.byId(mine(exchange.request()).userId()).orElseThrow(() -> new Unauthorized("login required"));
        return logins.confirm(user, password, Web.address(exchange.request(), proxies));
    }

    /** The session of this request, which has to be a live one. */
    private SessionStore.Session mine(Request request) {
        if (session(request, false).isEmpty()) throw new Unauthorized("login required");
        SessionStore.Session here = store.get(key(cookie(request, cookieName())));
        if (here == null) throw new Unauthorized("login required");   // ended just now by another request
        return here;
    }

    /** {@link Users#logoutAll}. */
    public void logoutAll(String userId) { users.logoutAll(userId); }

    /** {@link Users#forget}. */
    public void forget(String userId) { users.forget(userId); }

    private String end(Request request) {
        String token = cookie(request, cookieName());
        if (token == null) return null;
        String key = key(token);
        SessionStore.Session session = store.get(key);
        store.remove(key);
        if (session == null) return null;
        String userId = session.userId();
        return userId.startsWith(ENROL) ? userId.substring(ENROL.length()) : userId;
    }

    private static Exchange current() {
        if (!CURRENT.isBound()) throw new IllegalStateException("logging in and out happens while a request is handled");
        return CURRENT.get();
    }

    private SetCookie cookie(String token) {
        SetCookie cookie = SetCookie.of(cookieName(), token);
        return secureCookie ? cookie : cookie.insecure();
    }

    private String deviceName() { return secureCookie ? "__Host-device" : "device"; }

    private String pendingName() { return secureCookie ? "__Host-login" : "login"; }

    private static String cookie(Request request, String name) {
        String wanted = name + "=";
        for (String header : request.headers().all("Cookie")) {
            for (String pair : header.split(";")) {
                String p = pair.strip();
                if (p.startsWith(wanted)) return p.substring(wanted.length());
            }
        }
        return null;
    }
}
