package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Start;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.SocketHandler;
import io.github.b077as.summer.http.WebSocket;
import io.github.b077as.summer.web.Access;
import io.github.b077as.summer.web.Filter;
import io.github.b077as.summer.web.Forbidden;
import io.github.b077as.summer.web.Guard;
import io.github.b077as.summer.web.Unauthorized;

import java.io.IOException;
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
 */
@Component
public class SecurityGuard implements Guard {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");

    private record Declared(Method method, String path, Access access) { }

    private final List<Authenticator> authenticators;
    private final List<Rules.Rule> rules;
    private final SecurityDefault fallback;
    private final List<Declared> routes = Collections.synchronizedList(new ArrayList<>());
    private final Set<Live> sockets = ConcurrentHashMap.newKeySet();
    private final long recheckAfter;

    public SecurityGuard(List<Authenticator> authenticators, Optional<SecurityRules> rules,
                         @Config("security.default") @Default("login") SecurityDefault fallback,
                         @Config("security.socket.recheck") @Default("1m") Duration recheck) {
        this.recheckAfter = recheck.toNanos();
        this.authenticators = List.copyOf(authenticators);
        Rules written = new Rules();
        rules.ifPresent(r -> r.rules(written));
        this.rules = written.list();
        this.fallback = fallback;
    }

    @Override public void around(Exchange exchange, String[] path, Filter.Next next) throws Exception {
        if (Auth.bound()) {   // only Auth.as around an in-process call can have done this: a server thread starts unbound
            next.proceed();
            return;
        }
        Auth.lookingUp(() -> identify(exchange.request()), next::proceed);
    }

    private User identify(Request request) throws Exception {
        for (Authenticator authenticator : authenticators) {
            User user = authenticator.authenticate(request).orElse(null);
            if (user != null) return user;
        }
        return null;
    }

    @Override public SocketHandler protect(SocketHandler handler, Request request, Access access, String[] path) {
        return new Live(handler, request, access, path.clone(), Auth.userOrNull());
    }

    /**
     * Looks again at who is behind each open socket of this user, and closes those where that is no longer the same user or
     * they may no longer be there: after a logout, a ban or a changed role.
     */
    public void recheckSockets(String userId) {
        for (Live live : sockets) {
            if (live.user == null || !live.user.id().equals(userId)) continue;
            try {
                live.refresh();
                if (live.user == null || !live.user.id().equals(userId) || !live.allowed()) live.drop();
            } catch (Exception e) {
                LOG.log(System.Logger.Level.WARNING, "security: could not check a socket, closing it", e);
                live.drop();
            }
        }
    }

    /**
     * A socket's handler with the caller bound around each call, so that {@link Auth#user()} works there as in a route. Who
     * that is comes from the opening request, and is read again when older than {@code security.socket.recheck}.
     */
    private final class Live implements SocketHandler {
        private final SocketHandler handler;
        private final Request request;
        private final Access access;
        private final String[] path;
        volatile User user;
        private volatile long read = System.nanoTime();
        private volatile WebSocket socket;

        Live(SocketHandler handler, Request request, Access access, String[] path, User user) {
            this.handler = handler;
            this.request = request;
            this.access = access;
            this.path = path;
            this.user = user;
        }

        void refresh() throws Exception {
            user = identify(request);
            read = System.nanoTime();
        }

        boolean allowed() throws Exception {
            boolean[] allowed = {true};
            Auth.as(user, () -> {
                try {
                    check(access, path);
                } catch (Unauthorized | Forbidden e) {
                    allowed[0] = false;
                }
            });
            return allowed[0];
        }

        void drop() {
            sockets.remove(this);
            WebSocket open = socket;
            if (open != null) open.close(1008, "signed out");
        }

        /** False, with the socket closed, when the caller may not send any more. */
        private boolean current() throws Exception {
            if (System.nanoTime() - read > recheckAfter) refresh();
            if (allowed()) return true;
            drop();
            return false;
        }

        @Override public void open(WebSocket opened) throws Exception {
            socket = opened;
            sockets.add(this);
            Auth.as(user, () -> handler.open(opened));
        }

        @Override public void message(WebSocket from, String text) throws Exception {
            if (current()) Auth.as(user, () -> handler.message(from, text));
        }

        @Override public void message(WebSocket from, byte[] binary) throws Exception {
            if (current()) Auth.as(user, () -> handler.message(from, binary));
        }

        @Override public void closed(WebSocket gone, int code, String reason) throws Exception {
            sockets.remove(this);
            Auth.as(user, () -> handler.closed(gone, code, reason));
        }

        @Override public List<String> protocols() { return handler.protocols(); }

        @Override public boolean compression() { return handler.compression(); }

        @Override public boolean allowOrigin(String origin, Request opening) { return handler.allowOrigin(origin, opening); }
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
    public void report() {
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
    }
}
