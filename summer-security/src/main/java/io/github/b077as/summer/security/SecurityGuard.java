package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.PostInit;
import io.github.b077as.summer.core.PreDispose;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.http.BodyWriter;
import io.github.b077as.summer.http.CidrSet;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.SocketHandler;
import io.github.b077as.summer.http.WebSocket;
import io.github.b077as.summer.web.Access;
import io.github.b077as.summer.web.BadRequest;
import io.github.b077as.summer.web.CurrentSite;
import io.github.b077as.summer.web.Filter;
import io.github.b077as.summer.web.Forbidden;
import io.github.b077as.summer.web.Guard;
import io.github.b077as.summer.web.Unauthorized;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Enforces the annotations and the {@link SecurityRules}. A test can ask it which routes are open:
 *
 * <pre>{@code assertEquals(List.of("GET /health"), guard.publicRoutes()); }</pre>
 *
 * Sockets and event streams outlive the request that opened them, so who they belong to is read again every
 * {@code security.socket.recheck}; they are closed when that user is gone or their roles or permissions have changed.
 */
@Component
public class SecurityGuard implements Guard {
    /** Which authenticator identified the caller of the request or socket at hand; filled when somebody asks who it is. */
    private static final ScopedValue<Class<?>[]> HOW = ScopedValue.newInstance();

    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    /** How many routes one line of the log names. */
    private static final int NAMED = 10;

    /** The request at hand, or the one that opened the socket: where an open route's limit finds the client's address. */
    private static final ScopedValue<Request> REQUEST = ScopedValue.newInstance();

    private record Declared(Method method, String path, Access access, String site) { }

    private final List<Authenticator> authenticators;
    private final Events events;
    private final List<Rules.Rule> rules;
    private final SecurityDefault fallback;
    private final boolean strictPaths;
    private final long recheckNanos;
    private final List<Declared> routes = Collections.synchronizedList(new ArrayList<>());
    private final Set<Live> live = ConcurrentHashMap.newKeySet();
    private volatile Thread sweeper;
    private final Set<String> sites = ConcurrentHashMap.newKeySet();
    /** How many of the rules open a login page: they count on whichever site serves the login. */
    private final int loginRules;
    private final Set<String> loginSites = ConcurrentHashMap.newKeySet();
    private final RateLimiter limits;
    private final CidrSet proxies;
    private final AtomicBoolean proxyWarned = new AtomicBoolean();

    public SecurityGuard(List<Authenticator> authenticators, Optional<SecurityRules> rules, List<LoginPage> loginPages, Events events,
                         RateLimiter limits, @Config("web.forwarded.trusted") @Default("") List<String> proxies,
                         @Config("security.default") @Default("login") SecurityDefault fallback,
                         @Config("security.strict-paths") @Default("true") boolean strictPaths,
                         @Config("security.socket.recheck") @Default("1m") Duration recheck) {
        this.authenticators = List.copyOf(authenticators);
        this.events = events;
        this.limits = limits;
        this.proxies = Web.proxies(proxies);
        Rules written = new Rules();
        for (LoginPage page : loginPages) if (!page.loginPage().isEmpty()) written.open(page.loginPage());
        this.loginRules = written.list().size();
        rules.ifPresent(r -> r.rules(written));
        this.rules = written.list();
        this.fallback = fallback;
        this.strictPaths = strictPaths;
        if (recheck.toMillis() < 1) throw new IllegalArgumentException("security.socket.recheck is a positive time");
        this.recheckNanos = recheck.toNanos();
    }

    @Override public void around(Exchange exchange, String[] path, Filter.Next next) throws Exception {
        if (strictPaths) refuseAmbiguous(path);
        ScopedValue.where(REQUEST, exchange.request()).<Void, Exception>call(() -> {
            identified(exchange, path, next);
            return null;
        });
    }

    private void identified(Exchange exchange, String[] path, Filter.Next next) throws Exception {
        Filter.Next then = () -> {
            next.proceed();
            exchange.response().wrapStream(writer -> protect(writer, exchange.request()));
        };
        if (Auth.bound()) {   // only Auth.as around an in-process call can have done this: a server thread starts unbound
            then.proceed();
            return;
        }
        Class<?>[] how = new Class<?>[1];
        ScopedValue.where(HOW, how).<Void, Exception>call(() -> {
            Auth.lookingUp(() -> identify(exchange.request(), false, how), () -> {
                try {
                    then.proceed();
                } catch (Forbidden refused) {   // nobody caught it on the way
                    denied(path);
                    throw refused;
                }
                if (how[0] != null && exchange.response().status() == Status.FORBIDDEN.code()) denied(path);
            });
            return null;
        });
        // an answer to somebody in particular is not for a shared cache, whatever their credential was
        if (how[0] != null) {
            String cache = exchange.response().headers().first("Cache-Control");
            if (cache == null) exchange.response().setHeader("Cache-Control", "no-store");
            else if (!cache.contains("private") && !cache.contains("no-store")) exchange.response().setHeader("Cache-Control", "private, " + cache);
        }
    }

    /**
     * An encoded slash or backslash, a control character or a second layer of encoding means something else to whatever
     * reads the path next than to the rules that just looked at it.
     */
    private static void refuseAmbiguous(String[] path) {
        for (String segment : path) {
            for (int i = 0; i < segment.length(); i++) {
                char c = segment.charAt(i);
                if (c < 0x20 || c == 0x7f || c == '/' || c == '\\' || c == '%' || c == '\u2028' || c == '\u2029') {
                    throw new BadRequest("the path holds a character that is not allowed there");
                }
            }
        }
    }

    private User identify(Request request, boolean passive, Class<?>[] how) throws Exception {
        for (Authenticator authenticator : authenticators) {
            User user = (passive ? authenticator.recheck(request) : authenticator.authenticate(request)).orElse(null);
            if (user == null) continue;
            if (how != null) how[0] = authenticator.getClass();
            return user;
        }
        return null;
    }

    private Rules.Rule rule(String[] path) {
        int at = position(path);
        return at == rules.size() ? null : rules.get(at);
    }

    /** Of the first rule for the path, which is the one that counts; the number of rules if there is none. */
    private int position(String[] path) {
        String site = CurrentSite.current();
        for (int i = 0; i < rules.size(); i++) if (applies(i, site) && rules.get(i).pattern.matches(path)) return i;
        return rules.size();
    }

    private boolean applies(int index, String site) {
        Rules.Rule rule = rules.get(index);
        if (rule.site != null) return rule.site.equals(site);
        return site.isEmpty() || !rule.open || index < loginRules && loginSites.contains(site);
    }

    @Override public void site(String name) { sites.add(name); }

    /** Whether a stranger is turned away. */
    private boolean needsLogin(Access access, Rules.Rule rule) {
        if (access.login() || rule != null && (!rule.roles.isEmpty() || !rule.permission.isEmpty())) return true;
        if (access.open() || rule != null && rule.open) return false;
        return rule != null || fallback == SecurityDefault.LOGIN;
    }

    @Override public void check(Access access, String[] path) {
        Rules.Rule rule = rule(path);
        User user = null;
        if (needsLogin(access, rule)) {
            user = Auth.userOrNull();
            if (user == null) throw new Unauthorized("login required");
            boolean allowed = permits(user, access.roles(), access.permission());
            if (allowed && rule != null) allowed = permits(user, rule.roles, rule.permission) && cameBy(rule.by);
            if (!allowed) {
                throw new Forbidden("not allowed");
            }
        }
        if (access.limit() != null) count(access.limit(), user);   // last: a refused caller uses up nothing
    }

    @Override public void checkFile(String[] path, boolean front) { check(forFile(rule(path), front), path); }

    @Override public boolean openFile(String[] path, boolean front) {
        Rules.Rule rule = rule(path);
        return !needsLogin(forFile(rule, front), rule);
    }

    /** A front end's files are open where nobody wrote a rule: a rule, with a role or without, closes them as it says. */
    private static Access forFile(Rules.Rule rule, boolean front) { return front && rule == null ? Access.PUBLIC : Access.UNSAID; }

    @Override public void checkIndex(String[] asked, String[] file) {
        if (position(file) < position(asked)) check(Access.UNSAID, file);
    }

    /** By user where the route needed one anyway, else by address, so that a limit never causes a user to be looked up. */
    private void count(Access.Limit limit, User user) {
        String caller;
        if (user != null) {
            caller = "u:" + user.id();
        } else {
            Request request = REQUEST.isBound() ? REQUEST.get() : null;
            caller = "a:" + (request == null ? "" : Web.network(Web.address(request, proxies)));
            if (request != null) warnOfProxy(request);
        }
        limits.check("route:" + limit.route() + ' ' + caller, limit.max(), limit.per());
    }

    private void warnOfProxy(Request request) {
        if (request.headers().first("X-Forwarded-For") != null && !proxies.contains(request.remoteAddress())
                && proxyWarned.compareAndSet(false, true)) {
            LOG.log(System.Logger.Level.WARNING, "security: a limit counts by address and a request came with X-Forwarded-For "
                    + "from a peer not in web.forwarded.trusted. Behind a proxy that is not listed, all callers share one limit");
        }
    }

    private void denied(String[] path) {
        User user = Auth.userOrNull();
        if (user != null) Audit.publish(events, new SecurityEvent.Denied(user.id(), "route", Audit.clean("/" + String.join("/", path))));
    }

    @Override public void refused(String what) {
        User user = Auth.userOrNull();
        if (user != null) Audit.publish(events, new SecurityEvent.Denied(user.id(), "message", Audit.clean(what)));
    }

    /** Nothing is let through a rule about how to log in unless it is known how that was. */
    private static boolean cameBy(List<Class<?>> wanted) {
        if (wanted.isEmpty()) return true;
        Class<?> how = HOW.isBound() ? HOW.get()[0] : null;
        return how != null && wanted.stream().anyMatch(w -> w.isAssignableFrom(how));
    }

    private static boolean permits(User user, List<String> anyRole, String permission) {
        return (anyRole.isEmpty() || !Collections.disjoint(user.roles(), anyRole))
                && (permission.isEmpty() || user.permissions().contains(permission));
    }

    // ------------------------------------------------------------------ what stays open

    /** The caller of a socket or stream: who they were, and whether that still holds. */
    private abstract class Live {
        final Request request;
        volatile User user;
        volatile boolean revoked;
        final Class<?>[] how = {HOW.isBound() ? HOW.get()[0] : null};
        /** Kept, because they are looked at again from outside any request. */
        private final String site = CurrentSite.current();
        private volatile long active = System.nanoTime();

        Live(Request request, User user) {
            this.request = request;
            this.user = user;
        }

        /** Looks again; drops this when the user is not who they were. */
        void verify(boolean passive) {
            User before = user;
            if (revoked || before == null) return;
            try {
                User now = CurrentSite.in(site, () -> identify(request, passive, null));
                if (now == null || !now.id().equals(before.id()) || !now.roles().equals(before.roles())
                        || !now.permissions().equals(before.permissions())) {
                    revoke();
                } else {
                    user = now;
                }
            } catch (Unauthorized | Forbidden gone) {
                revoke();
            } catch (Exception | Error e) {
                LOG.log(System.Logger.Level.WARNING, "security: could not check an open connection, closing it", e);
                revoke();
            }
        }

        /** As {@link #verify}, and counts as activity of the user now and then. */
        void used() {
            if (System.nanoTime() - active <= recheckNanos) return;
            active = System.nanoTime();
            verify(false);
        }

        void revoke() {
            revoked = true;
            live.remove(this);
        }
    }

    @Override public SocketHandler protect(SocketHandler handler, Request request, Access access, String[] path) {
        return new Socket(handler, request, Auth.userOrNull());
    }

    /** A socket's handler with the caller bound around each call, so that {@link Auth#user()} works there as in a route. */
    private final class Socket extends Live implements SocketHandler {
        private final SocketHandler handler;
        private volatile WebSocket socket;
        /** Whether the handler knows of it. */
        private boolean told;

        Socket(SocketHandler handler, Request request, User user) {
            super(request, user);
            this.handler = handler;
        }

        @Override void revoke() {
            super.revoke();
            WebSocket open = socket;
            if (open != null) open.close(1008, "signed out");
        }

        @Override public void open(WebSocket opened) throws Exception {
            socket = opened;
            live.add(this);
            verify(true);   // a logout during the handshake came before anyone could tell us
            if (revoked) return;
            told = true;
            as(() -> handler.open(opened));
        }

        @Override public void message(WebSocket from, String text) throws Exception {
            used();
            if (!revoked) as(() -> handler.message(from, text));
        }

        @Override public void message(WebSocket from, byte[] binary) throws Exception {
            used();
            if (!revoked) as(() -> handler.message(from, binary));
        }

        @Override public void closed(WebSocket gone, int code, String reason) throws Exception {
            live.remove(this);
            if (told) as(() -> handler.closed(gone, code, reason));
        }

        private void as(Call call) throws Exception {
            ScopedValue.where(HOW, how).where(REQUEST, request).<Void, Exception>call(() -> {
                Auth.as(user, call::run);
                return null;
            });
        }

        @Override public List<String> protocols() { return handler.protocols(); }

        @Override public boolean compression() { return handler.compression(); }

        @Override public int maxMessageBytes() { return handler.maxMessageBytes(); }

        @Override public boolean allowOrigin(String origin, Request opening) { return handler.allowOrigin(origin, opening); }
    }

    private interface Call {
        void run() throws Exception;
    }

    /** A streamed body written with the caller bound; once their login is gone, writing fails and the stream ends. */
    private BodyWriter protect(BodyWriter writer, Request request) {
        User user;
        try {
            user = Auth.userOrNull();
        } catch (Unauthorized | Forbidden wrong) {   // an open route with a bad credential: a stranger's stream
            user = null;
        }
        if (user == null) return writer;
        Live stream = new Live(request, user) { };
        return out -> {
            live.add(stream);
            try {
                stream.verify(true);
                OutputStream checked = new FilterOutputStream(out) {
                    private void allowed() throws IOException {
                        if (stream.revoked) throw new IOException("signed out");
                    }

                    @Override public void write(int b) throws IOException {
                        allowed();
                        out.write(b);
                    }

                    @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                        allowed();
                        out.write(bytes, offset, length);
                    }

                    @Override public void close() throws IOException { out.close(); }
                };
                IOException[] failed = new IOException[1];
                Auth.as(stream.user, () -> {
                    try {
                        writer.writeTo(checked);
                    } catch (IOException e) {
                        failed[0] = e;
                    }
                });
                if (failed[0] != null) throw failed[0];
            } catch (IOException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            } finally {
                live.remove(stream);
            }
        };
    }

    /** Looks again, now, at everything this user holds open: after a logout, a ban or a changed role. */
    public void recheckSockets(String userId) {
        for (Live open : live) {
            User user = open.user;
            if (user != null && user.id().equals(userId)) open.verify(true);
        }
    }

    /** Looks again at everything anybody holds open. */
    public void recheckSockets() {
        for (Live open : live) open.verify(true);
    }

    // ------------------------------------------------------------------ life

    @Override public void declare(Method method, String path, Access access) {
        String site = CurrentSite.current();
        if (method == Method.POST && path.equals("/login")) loginSites.add(site);
        routes.add(new Declared(method, path, access, site));
    }

    /** Every route a stranger can reach for at least one path, as {@code GET /health}, sorted. */
    public List<String> publicRoutes() {
        List<String> out = new ArrayList<>();
        synchronized (routes) {
            for (Declared route : routes) {
                if (reachableByStrangers(route)) out.add(route.method + " " + route.path + (route.site.isEmpty() ? "" : " (" + route.site + ")"));
            }
        }
        Collections.sort(out);
        return out;
    }

    private boolean reachableByStrangers(Declared route) {
        String[] template = route.path.substring(1).split("/", -1);
        for (int i = 0; i < rules.size(); i++) {
            if (!applies(i, route.site)) continue;
            Rules.Rule rule = rules.get(i);
            PathPattern.Overlap overlap = rule.pattern.overlap(template);
            if (overlap == PathPattern.Overlap.NONE) continue;
            if (!needsLogin(route.access, rule)) return true;
            if (overlap == PathPattern.Overlap.ALL) return false;
        }
        return !needsLogin(route.access, null);
    }

    /** One line, however many routes there are. Where login is the rule, it names the exceptions. */
    static String summary(int routes, List<String> open, boolean publicByDefault) {
        String all = "security: " + routes + (routes == 1 ? " route, " : " routes, ");
        String by = publicByDefault ? " (security.default=public)" : "";
        if (routes > 0 && open.size() == routes && publicByDefault) return all + "all public" + by;
        return all + (routes - open.size()) + " require login, " + open.size() + " public" + (open.isEmpty() || publicByDefault ? by : ": " + some(open));
    }

    /** The first few; the whole list is in the log at {@code DEBUG}. */
    private static String some(List<String> all) {
        if (all.size() <= NAMED) return String.join(", ", all);
        return String.join(", ", all.subList(0, NAMED)) + " and " + (all.size() - NAMED) + " more (all of them at DEBUG)";
    }

    @PostInit
    public void start() {
        for (Rules.Rule rule : rules) {
            // a restriction written for a misspelled site would restrict nothing
            if (rule.site != null && !sites.contains(rule.site)) {
                throw new IllegalStateException("security rules name the site \"" + rule.site + "\", and there is no such @Site");
            }
        }
        List<String> open = publicRoutes();
        LOG.log(System.Logger.Level.INFO, summary(routes.size(), open, fallback == SecurityDefault.PUBLIC));
        List<String> paths = rules.stream().filter(rule -> rule.open).map(rule -> rule.pattern.toString()).toList();
        if (!paths.isEmpty()) LOG.log(System.Logger.Level.INFO, "security: open paths: " + some(paths));
        for (String route : open) LOG.log(System.Logger.Level.DEBUG, "security: public: {0}", route);
        for (String path : paths) LOG.log(System.Logger.Level.DEBUG, "security: open path: {0}", path);
        // an application where everything is public has nobody to log in
        boolean everybody = fallback == SecurityDefault.PUBLIC && open.size() == routes.size() && paths.size() == rules.size();
        if (authenticators.isEmpty() && !everybody) {
            LOG.log(System.Logger.Level.WARNING, "security: no Authenticator component, so nobody can log in");
        }
        if (!strictPaths) LOG.log(System.Logger.Level.WARNING, "security: ambiguous paths are let through (security.strict-paths=false)");
        sweeper = Thread.ofVirtual().name("summer-security-recheck").start(() -> {
            try {
                while (true) {
                    Thread.sleep(Duration.ofNanos(recheckNanos));
                    try {
                        for (Live item : live) item.verify(true);
                    } catch (RuntimeException | Error e) {   // or nothing that is open would be looked at again
                        LOG.log(System.Logger.Level.ERROR, "security: the check of open connections failed", e);
                    }
                }
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @PreDispose
    public void stop() {
        Thread running = sweeper;
        if (running != null) running.interrupt();
    }
}
