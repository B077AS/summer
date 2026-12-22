package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Start;
import io.github.b077as.summer.core.Stop;
import io.github.b077as.summer.http.BodyWriter;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.SocketHandler;
import io.github.b077as.summer.http.WebSocket;
import io.github.b077as.summer.web.Access;
import io.github.b077as.summer.web.BadRequest;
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
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");

    private record Declared(Method method, String path, Access access) { }

    private final List<Authenticator> authenticators;
    private final List<Rules.Rule> rules;
    private final SecurityDefault fallback;
    private final boolean strictPaths;
    private final long recheckNanos;
    private final List<Declared> routes = Collections.synchronizedList(new ArrayList<>());
    private final Set<Live> live = ConcurrentHashMap.newKeySet();
    private volatile Thread sweeper;

    public SecurityGuard(List<Authenticator> authenticators, Optional<SecurityRules> rules, List<LoginPage> loginPages,
                         @Config("security.default") @Default("login") SecurityDefault fallback,
                         @Config("security.strict-paths") @Default("true") boolean strictPaths,
                         @Config("security.socket.recheck") @Default("1m") Duration recheck) {
        this.authenticators = List.copyOf(authenticators);
        Rules written = new Rules();
        for (LoginPage page : loginPages) if (!page.loginPage().isEmpty()) written.open(page.loginPage());
        rules.ifPresent(r -> r.rules(written));
        this.rules = written.list();
        this.fallback = fallback;
        this.strictPaths = strictPaths;
        if (recheck.toMillis() < 1) throw new IllegalArgumentException("security.socket.recheck is a positive time");
        this.recheckNanos = recheck.toNanos();
    }

    @Override public void around(Exchange exchange, String[] path, Filter.Next next) throws Exception {
        if (strictPaths) refuseAmbiguous(path);
        Filter.Next then = () -> {
            next.proceed();
            exchange.response().wrapStream(writer -> protect(writer, exchange.request()));
        };
        if (Auth.bound()) {   // only Auth.as around an in-process call can have done this: a server thread starts unbound
            then.proceed();
            return;
        }
        Auth.lookingUp(() -> identify(exchange.request(), false), then::proceed);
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

    private User identify(Request request, boolean passive) throws Exception {
        for (Authenticator authenticator : authenticators) {
            User user = (passive ? authenticator.recheck(request) : authenticator.authenticate(request)).orElse(null);
            if (user != null) return user;
        }
        return null;
    }

    private Rules.Rule rule(String[] path) {
        for (Rules.Rule rule : rules) if (rule.pattern.matches(path)) return rule;
        return null;
    }

    /** Whether a stranger is turned away. */
    private boolean needsLogin(Access access, Rules.Rule rule) {
        if (access.login() || rule != null && (!rule.roles.isEmpty() || !rule.permission.isEmpty())) return true;
        if (access.open() || rule != null && rule.open) return false;
        return rule != null || fallback == SecurityDefault.LOGIN;
    }

    @Override public void check(Access access, String[] path) {
        Rules.Rule rule = rule(path);
        if (!needsLogin(access, rule)) return;
        User user = Auth.userOrNull();
        if (user == null) throw new Unauthorized("login required");
        require(user, access.roles(), access.permission());
        if (rule != null) require(user, rule.roles, rule.permission);
    }

    private static void require(User user, List<String> anyRole, String permission) {
        if (!anyRole.isEmpty() && Collections.disjoint(user.roles(), anyRole)
                || !permission.isEmpty() && !user.permissions().contains(permission)) {
            throw new Forbidden("not allowed");
        }
    }

    // ------------------------------------------------------------------ what stays open

    /** The caller of a socket or stream: who they were, and whether that still holds. */
    private abstract class Live {
        final Request request;
        volatile User user;
        volatile boolean revoked;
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
                User now = identify(request, passive);
                if (now == null || !now.id().equals(before.id()) || !now.roles().equals(before.roles())
                        || !now.permissions().equals(before.permissions())) {
                    revoke();
                } else {
                    user = now;
                }
            } catch (Unauthorized | Forbidden gone) {
                revoke();
            } catch (Exception e) {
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
            if (!revoked) Auth.as(user, () -> handler.open(opened));
        }

        @Override public void message(WebSocket from, String text) throws Exception {
            used();
            if (!revoked) Auth.as(user, () -> handler.message(from, text));
        }

        @Override public void message(WebSocket from, byte[] binary) throws Exception {
            used();
            if (!revoked) Auth.as(user, () -> handler.message(from, binary));
        }

        @Override public void closed(WebSocket gone, int code, String reason) throws Exception {
            live.remove(this);
            Auth.as(user, () -> handler.closed(gone, code, reason));
        }

        @Override public List<String> protocols() { return handler.protocols(); }

        @Override public boolean compression() { return handler.compression(); }

        @Override public boolean allowOrigin(String origin, Request opening) { return handler.allowOrigin(origin, opening); }
    }

    /** A streamed body written with the caller bound; once their login is gone, writing fails and the stream ends. */
    private BodyWriter protect(BodyWriter writer, Request request) {
        User user;
        try {
            user = Auth.userOrNull();
        } catch (Unauthorized wrong) {   // an open route with a bad credential: a stranger's stream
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

    // ------------------------------------------------------------------ life

    @Override public void declare(Method method, String path, Access access) {
        routes.add(new Declared(method, path, access));
    }

    /** Every route a stranger can reach for at least one path, as {@code GET /health}, sorted. */
    public List<String> publicRoutes() {
        List<String> out = new ArrayList<>();
        synchronized (routes) {
            for (Declared route : routes) if (reachableByStrangers(route)) out.add(route.method + " " + route.path);
        }
        Collections.sort(out);
        return out;
    }

    private boolean reachableByStrangers(Declared route) {
        String[] template = route.path.substring(1).split("/", -1);
        for (Rules.Rule rule : rules) {
            PathPattern.Overlap overlap = rule.pattern.overlap(template);
            if (overlap == PathPattern.Overlap.NONE) continue;
            if (!needsLogin(route.access, rule)) return true;
            if (overlap == PathPattern.Overlap.ALL) return false;
        }
        return !needsLogin(route.access, null);
    }

    @Start
    public void start() {
        List<String> open = publicRoutes();
        LOG.log(System.Logger.Level.INFO, "security: " + routes.size() + " routes, " + (routes.size() - open.size())
                + " require login, " + open.size() + " PUBLIC" + (open.isEmpty() ? "" : ": " + String.join(", ", open))
                + (fallback == SecurityDefault.PUBLIC ? " (security.default=public)" : ""));
        for (Rules.Rule rule : rules) {
            if (rule.open) LOG.log(System.Logger.Level.INFO, "security: open path " + rule.pattern);
        }
        if (authenticators.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "security: no Authenticator component, so nobody can log in");
        }
        if (!strictPaths) LOG.log(System.Logger.Level.WARNING, "security: ambiguous paths are let through (security.strict-paths=false)");
        sweeper = Thread.ofVirtual().name("summer-security-recheck").start(() -> {
            try {
                while (true) {
                    Thread.sleep(Duration.ofNanos(recheckNanos));
                    for (Live item : live) item.verify(true);
                }
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @Stop
    public void stop() {
        Thread running = sweeper;
        if (running != null) running.interrupt();
    }
}
