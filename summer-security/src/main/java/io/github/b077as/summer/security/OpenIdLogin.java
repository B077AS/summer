package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.Client;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Filter;
import io.github.b077as.summer.web.Get;
import io.github.b077as.summer.web.HttpError;
import io.github.b077as.summer.web.SetCookie;
import io.github.b077as.summer.web.Unauthorized;

import java.io.IOException;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * {@code @Use(OpenIdLogin.class)}: "log in with" Keycloak, Google, Entra and the like (OpenID Connect, authorization code
 * with PKCE).
 *
 * <pre>
 * security.openid.issuer=https://login.example.com/realms/shop
 * security.openid.client-id=shop
 * security.openid.client-secret=...
 * security.openid.redirect-uri=https://shop.example.com/login/openid/callback
 * </pre>
 *
 * A link to {@code /login/openid} (with {@code ?next=/somewhere}) starts it; with no {@link FormLogin}, a browser asking
 * for a protected page is sent there by itself. What follows is an ordinary session, ended by
 * {@link Sessions#logout()}; the login at the provider goes on. The application writes an {@link OpenIdUsers} and a
 * {@link UserStore}. On {@code localhost} the redirect address need not be configured.
 */
@Controller
@Use(Sessions.class)
public class OpenIdLogin implements Filter {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final String PATH = "/login/openid";
    private static final Pattern LOCAL = Pattern.compile("/(?![/\\\\])[\\x21-\\x5b\\x5d-\\x7e]*");
    private static final Duration PENDING = Duration.ofMinutes(10);
    private static final long DISCOVERED_FOR = 60 * 60_000L;
    private static final long PAUSE = Duration.ofSeconds(30).toNanos();

    private record Provider(String authorize, String token, boolean namesItself, long until) { }

    private final Sessions sessions;
    private final OpenIdUsers users;
    private final UserStore store;
    private final Https https;
    private final Events events;
    private final boolean formLogin;
    private final String issuer;
    private final String clientId;
    private final String clientSecret;
    private final String redirectUri;
    private final String scope;
    private final boolean secureCookie;
    private final Fetch http;
    private final KeySet keys;
    private volatile Provider provider;
    private final ReentrantLock discovering = new ReentrantLock();
    private long failed = System.nanoTime() - PAUSE;   // under the lock

    public OpenIdLogin(Sessions sessions, OpenIdUsers users, UserStore store, Https https, Events events, Optional<FormLogin> formLogin,
                       @Config("security.openid.issuer") @Default("") String issuer,
                       @Config("security.openid.client-id") @Default("") String clientId,
                       @Config("security.openid.client-secret") @Default("") String clientSecret,
                       @Config("security.openid.redirect-uri") @Default("") String redirectUri,
                       @Config("security.openid.scope") @Default("openid profile email") String scope,
                       @Config("security.session.secure-cookie") @Default("true") boolean secureCookie,
                       @Config("security.require-https") @Default("true") boolean requireHttps) {
        if (issuer.isEmpty() || clientId.isEmpty()) {
            throw new IllegalArgumentException("OpenIdLogin needs security.openid.issuer and security.openid.client-id");
        }
        this.sessions = sessions;
        this.users = users;
        this.store = store;
        this.https = https;
        this.events = events;
        this.formLogin = formLogin.isPresent();
        this.issuer = issuer;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.redirectUri = redirectUri;
        this.scope = scope;
        this.secureCookie = secureCookie;
        this.http = new Fetch(!requireHttps);
        http.safe(issuer);
        this.keys = new KeySet(issuer, "", !requireHttps, Duration.ofMinutes(10), Duration.ofSeconds(30), Duration.ofHours(24));
    }

    private String cookieName() { return secureCookie ? "__Host-openid" : "openid"; }

    /** Sends the browser to the provider, remembering in a cookie what has to match when it comes back. */
    @Get("/login/openid") @Public
    public void start(Optional<String> next, Request request, Response response) {
        https.check(request);
        Provider found = provider();
        String state = Secrets.random(32);
        String nonce = Secrets.random(32);
        String verifier = Secrets.random(32);
        String wanted = next.filter(n -> n.length() <= 2048 && LOCAL.matcher(n).matches()).orElse("/");
        // in a cookie, not in memory: any instance can finish it, and only this browser holds it
        cookie(String.join(".", state, nonce, verifier, base64(wanted.getBytes(StandardCharsets.UTF_8))))
                .maxAge(PENDING).addTo(response);
        Map<String, String> query = new LinkedHashMap<>();
        query.put("response_type", "code");
        query.put("client_id", clientId);
        query.put("redirect_uri", redirectUri(request));
        query.put("scope", scope);
        query.put("state", state);
        query.put("nonce", nonce);
        query.put("code_challenge", base64(sha256(verifier)));
        query.put("code_challenge_method", "S256");
        response.status(Status.SEE_OTHER).setHeader("Cache-Control", "no-store")
                .setHeader("Location", found.authorize + (found.authorize.indexOf('?') < 0 ? "?" : "&") + form(query));
    }

    @Get("/login/openid/callback") @Public
    public void callback(Optional<String> code, Optional<String> state, Optional<String> iss, Optional<String> error,
                         Client client, Request request, Response response) {
        https.check(request);
        try {
            String[] pending = pending(request);
            // the state ties the answer to this browser: without it, anyone could log a victim into the attacker's account
            if (pending == null || !same(state.orElse(""), pending[0])) throw refused("no login is under way here");
            expire(response);   // only now: a stray request must not cancel a login in progress
            Provider found = provider();
            // RFC 9207: an answer says who it is from, and it must be who was asked
            if (iss.isPresent() ? !iss.get().equals(issuer) : found.namesItself) throw refused("an answer from another provider");
            if (error.isPresent() || code.isEmpty()) throw refused("the provider did not log the user in");
            Map<String, Object> claims = claims(exchange(found, code.get(), pending[2], redirectUri(request)), pending[1]);
            User user = users.byIdentity(claims).orElseThrow(() -> refused("no account for this login"));
            // without this, a browser would be sent round between here and the provider for ever
            if (store.byId(user.id()).isEmpty()) throw refused("no account for this login");
            sessions.start(user, false, "openid");
            String next = new String(Base64.getUrlDecoder().decode(pending[3]), StandardCharsets.UTF_8);
            response.status(Status.SEE_OTHER).setHeader("Cache-Control", "no-store")
                    .setHeader("Location", LOCAL.matcher(next).matches() ? next : "/");
        } catch (Unauthorized e) {
            Audit.publish(events, new SecurityEvent.LoginFailed("", "openid", client.address()));
            throw e;
        }
    }

    private static Unauthorized refused(String why) { return new Unauthorized(why); }

    /** Swaps the code for the ID token, over a connection the browser never sees. */
    private String exchange(Provider found, String code, String verifier, String redirect) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", redirect);
        form.put("code_verifier", verifier);
        HttpRequest.Builder request = HttpRequest.newBuilder(http.safe(found.token))
                .header("Content-Type", "application/x-www-form-urlencoded");
        if (clientSecret.isEmpty()) {
            form.put("client_id", clientId);   // a public client: PKCE is what protects it
        } else {
            String pair = encode(clientId) + ":" + encode(clientSecret);
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)));
        }
        try {
            Object token = http.send(request.POST(HttpRequest.BodyPublishers.ofString(form(form)))).get("id_token");
            if (token instanceof String id) return id;
            throw refused("the provider sent no ID token");
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "security: the code was not exchanged: " + e.getMessage());
            throw refused("the provider did not log the user in");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw refused("interrupted");
        }
    }

    private Map<String, Object> claims(String token, String nonce) {
        String[] parts = Jose.parts(token);
        Map<String, Object> header = Jose.object(parts[0]);
        if (!(header.get("alg") instanceof String algorithm) || !List.of("RS256", "ES256", "EdDSA").contains(algorithm)
                || header.containsKey("crit") || header.get("kid") != null && !(header.get("kid") instanceof String)) {
            throw Jose.invalid();
        }
        boolean signed = keys.find((String) header.get("kid"), algorithm).stream()
                .anyMatch(k -> Jose.verifies(algorithm, k.key(), parts[0] + "." + parts[1], parts[2]));
        if (!signed) throw Jose.invalid();
        Map<String, Object> claims = Jose.object(parts[1]);
        Jose.subject(claims, issuer, clientId, System.currentTimeMillis() / 1000);
        Object party = claims.get("azp");
        if (party != null && !clientId.equals(party) || claims.get("aud") instanceof List<?> many && many.size() > 1 && party == null) {
            throw Jose.invalid();
        }
        // ties the token to the request that asked for it, so an old one cannot be replayed
        if (!(claims.get("nonce") instanceof String sent) || !same(sent, nonce)) throw Jose.invalid();
        claims.values().removeIf(v -> v == null);
        return java.util.Collections.unmodifiableMap(claims);
    }

    private Provider provider() {
        Provider known = provider;
        if (known != null && System.currentTimeMillis() < known.until) return known;
        // one asks, the others wait for what it finds; after a failure nobody asks for a while, or each stranger who opens
        // the login page would cost the provider a request and us a wait
        discovering.lock();
        try {
            if (provider != known) return provider;
            if (System.nanoTime() - failed < PAUSE) {
                if (known != null) return known;
                throw new HttpError(Status.SERVICE_UNAVAILABLE, "logging in is not possible right now");
            }
            return discover(known);
        } finally {
            discovering.unlock();
        }
    }

    private Provider discover(Provider known) {
        try {
            Map<String, Object> found = http.discover(issuer);
            if (!(found.get("authorization_endpoint") instanceof String authorize) || !(found.get("token_endpoint") instanceof String token)) {
                throw new IOException("the issuer names no endpoints for logging in");
            }
            http.safe(authorize);
            http.safe(token);
            boolean names = Boolean.TRUE.equals(found.get("authorization_response_iss_parameter_supported"));
            provider = new Provider(authorize, token, names, System.currentTimeMillis() + DISCOVERED_FOR);
            return provider;
        } catch (IOException | IllegalArgumentException e) {
            failed = System.nanoTime();
            LOG.log(System.Logger.Level.WARNING, "security: could not read about " + issuer + ": " + e.getMessage());
            if (known != null) return known;
            throw new HttpError(Status.SERVICE_UNAVAILABLE, "logging in is not possible right now");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HttpError(Status.SERVICE_UNAVAILABLE, "interrupted");
        }
    }

    /** Never built from a Host header that a stranger chose: only for this machine when not configured. */
    private String redirectUri(Request request) {
        if (!redirectUri.isEmpty()) return redirectUri;
        String host = request.headers().first("Host");
        if (host != null && Https.onThisMachine(request)) return (request.isSecure() ? "https://" : "http://") + host + PATH + "/callback";
        throw new IllegalStateException("set security.openid.redirect-uri: it is only worked out by itself on localhost");
    }

    @Override public void filter(Exchange exchange, Next next) throws Exception {
        next.proceed();
        Request request = exchange.request();
        Response response = exchange.response();
        String accept = request.headers().first("Accept");
        if (formLogin || response.status() != Status.UNAUTHORIZED.code() || accept == null || !accept.contains("text/html")
                || request.method() != Method.GET || request.rawPath().startsWith(PATH)) {
            return;   // a failed login must not start over by itself
        }
        response.status(Status.SEE_OTHER).body((byte[]) null)
                .setHeader("Location", PATH + "?next=" + encode(request.target()));
    }

    private SetCookie cookie(String value) {
        SetCookie cookie = SetCookie.of(cookieName(), value);
        return secureCookie ? cookie : cookie.insecure();
    }

    private void expire(Response response) {
        cookie("").maxAge(Duration.ZERO).addTo(response);
    }

    private String[] pending(Request request) {
        String wanted = cookieName() + "=";
        for (String header : request.headers().all("Cookie")) {
            for (String pair : header.split(";")) {
                String p = pair.strip();
                if (!p.startsWith(wanted)) continue;
                String[] parts = p.substring(wanted.length()).split("\\.", -1);
                return parts.length == 4 && !parts[0].isEmpty() ? parts : null;
            }
        }
        return null;
    }

    private static boolean same(String one, String other) {
        return MessageDigest.isEqual(one.getBytes(StandardCharsets.UTF_8), other.getBytes(StandardCharsets.UTF_8));
    }

    private static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }

    private static String form(Map<String, String> values) {
        StringBuilder out = new StringBuilder();
        values.forEach((k, v) -> out.append(out.isEmpty() ? "" : "&").append(k).append('=').append(encode(v)));
        return out.toString();
    }

    private static String base64(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
