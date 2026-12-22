package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.CidrSet;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.BadRequest;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Form;
import io.github.b077as.summer.web.Post;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;

/**
 * {@code @Use(PasswordReset.class)} adds {@code POST /password/forgot} (form field {@code login}) and
 * {@code POST /password/reset} (fields {@code token} and {@code password}). The application writes {@link ResetMessages}
 * and overrides {@link UserStore#passwordChanged}.
 * <p>
 * {@code forgot} answers the same whether or not there is such an account. A token works once, for
 * {@code security.reset.lifetime} (15 minutes), and asking again cancels it. A reset ends every session and refresh token,
 * logs nobody in and leaves a second factor as it was.
 */
@Controller
@Use({Security.class, Https.class, Users.class, MemoryResetStore.class})
public class PasswordReset {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final int MAX_LOGIN = 256;
    private static final int PER_ADDRESS = 20;
    private static final int PER_LOGIN = 3;
    private static final Duration WINDOW = Duration.ofMinutes(15);

    private final UserStore store;
    private final Users users;
    private final ResetStore resets;
    private final ResetMessages messages;
    private final RateLimiter limits;
    private final Events events;
    private final Https https;
    private final long lifetime;
    private final CidrSet proxies;
    private final List<String> trustedOrigins;
    private final Semaphore sending = new Semaphore(100);

    public PasswordReset(UserStore store, Users users, ResetStore resets, ResetMessages messages, RateLimiter limits,
                         Events events, Https https,
                         @Config("security.reset.lifetime") @Default("15m") Duration lifetime,
                         @Config("web.forwarded.trusted") @Default("") List<String> proxies,
                         @Config("security.trusted-origins") @Default("") List<String> trustedOrigins) {
        this.store = store;
        this.users = users;
        this.resets = resets;
        this.messages = messages;
        this.limits = limits;
        this.events = events;
        this.https = https;
        this.lifetime = lifetime.toMillis();
        this.proxies = Web.proxies(proxies);
        this.trustedOrigins = List.copyOf(trustedOrigins);
        if (this.lifetime < 1) throw new IllegalArgumentException("security.reset.lifetime is a positive time");
    }

    @Post("/password/forgot") @Public
    public void forgot(Form form, Request request, Response response) {
        check(request);
        String login = form.field("login").orElse("");
        if (login.isEmpty() || login.length() > MAX_LOGIN) throw new BadRequest("login is required");
        limits.check("forgot:" + login.strip().toLowerCase(Locale.ROOT), PER_LOGIN, WINDOW);
        response.status(Status.ACCEPTED);
        // off this thread, so that neither the answer nor the time it takes says whether the account is there
        if (!sending.tryAcquire()) {
            LOG.log(System.Logger.Level.WARNING, "security: too many password resets being sent, one was dropped");
            return;
        }
        Thread.ofVirtual().name("summer-security-reset").start(() -> {
            try {
                send(login);
            } catch (Exception e) {
                LOG.log(System.Logger.Level.WARNING, "security: a password reset could not be sent", e);
            } finally {
                sending.release();
            }
        });
    }

    private void send(String login) throws Exception {
        User user = store.byLogin(login).orElse(null);
        if (user == null || user.passwordHash() == null) return;   // no password here to reset
        String token = Secrets.random(32);
        resets.put(user.id(), Secrets.sha256(token), System.currentTimeMillis() + lifetime);
        messages.send(user, token);
    }

    @Post("/password/reset") @Public
    public void reset(Form form, Request request, Response response) {
        check(request);
        String hash = Secrets.sha256(form.field("token").orElse(""));
        String password = form.field("password").orElse("");
        String userId = resets.find(hash, System.currentTimeMillis()).orElseThrow(PasswordReset::invalid);
        User user = store.byId(userId).orElseThrow(PasswordReset::invalid);
        if (password.length() > Passwords.MAX_PASSWORD) throw new BadRequest("the password is too long");
        // before the token is spent: a poor choice may be made again
        Passwords.weakness(password, user.id()).ifPresent(why -> {
            throw new BadRequest(why);
        });
        String stored = Passwords.hash(password);
        if (!resets.take(hash)) throw invalid();
        store.passwordChanged(user, stored);
        users.logoutAll(userId);
        Audit.publish(events, new SecurityEvent.PasswordReset(userId));
        response.status(Status.NO_CONTENT);
    }

    private void check(Request request) {
        https.check(request);
        Web.refuseOtherSites(request, trustedOrigins);
        limits.check("reset-from:" + Web.network(Web.address(request, proxies)), PER_ADDRESS, WINDOW);
    }

    private static BadRequest invalid() { return new BadRequest("this link is not valid any more: ask for a new one"); }
}
