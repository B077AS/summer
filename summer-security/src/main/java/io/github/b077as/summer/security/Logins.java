package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Start;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.web.Unauthorized;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;

/**
 * The one place a password is checked, whichever way it arrived: the limits on guessing, the same answer in the same time
 * for a wrong login and a wrong password, and the events.
 */
@Component
@Use(MemoryLoginAttempts.class)
public class Logins {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final int MAX_LOGIN = 256;
    private static final long MAX_PADDING = 2_000_000_000L;

    /** Verified against when there is no such user, so that the answer takes as long. Nothing matches it. */
    private static final String DECOY = "$argon2id$v=19$m=19456,t=2,p=1$" + "A".repeat(22) + "$" + "A".repeat(43);

    private final UserStore users;
    private final LoginAttempts attempts;
    private final Events events;
    private final boolean bcrypt;
    private volatile boolean bcryptSeen;
    /** How long a check of a password has taken lately: every failure lasts this long. */
    private volatile long slowest;

    public Logins(UserStore users, LoginAttempts attempts, Events events, @Config("security.login.bcrypt") @Default("true") boolean bcrypt) {
        this.users = users;
        this.attempts = attempts;
        this.events = events;
        this.bcrypt = bcrypt;
    }

    @Start
    public void warmUp() {
        // bcrypt once, aside: from the first login on, a failure takes as long as the slower of the two kinds of hash
        if (!bcrypt) return;
        Thread.ofVirtual().name("summer-security-timing").start(() -> {
            long started = System.nanoTime();
            Passwords.verify("x", Passwords.bcrypt("y"));
            took((System.nanoTime() - started) / 2);
        });
    }

    /** @param hash what the password was verified against: not to be read again, since it may have changed by then */
    record Verified(User user, String hash) { }

    /** The user these belong to. {@code device} is the hash of a device cookie, or null. */
    Verified check(String login, String password, String address, String device, String method) {
        // nothing this long is a login or a password, and neither should be kept or hashed
        if (login.length() > MAX_LOGIN || password.length() > Passwords.MAX_PASSWORD) throw new Unauthorized("wrong login or password");
        String name = login.strip().toLowerCase(Locale.ROOT);
        String network = Web.network(address);
        long wait = attempts.attempt(name, network, device);
        if (wait > 0) {
            Audit.publish(events, new SecurityEvent.LockedOut(Audit.clean(name), method, address, wait));
            throw new TooManyAttempts(wait);
        }
        long started = System.nanoTime();
        User user = users.byLogin(login).orElse(null);
        String stored = user == null ? null : user.passwordHash();
        if (!bcrypt && !bcryptSeen && stored != null && stored.startsWith("$2")) {
            bcryptSeen = true;
            LOG.log(System.Logger.Level.WARNING, "security: there are bcrypt hashes, so set security.login.bcrypt=true: until then "
                    + "the time a login takes can tell which accounts exist");
        }
        boolean right = Passwords.verify(password, stored != null ? stored : DECOY);
        took(System.nanoTime() - started);
        if (stored == null || !right) {
            pad(started);
            Audit.publish(events, new SecurityEvent.LoginFailed(Audit.clean(name), method, address));
            throw new Unauthorized("wrong login or password");
        }
        attempts.succeeded(name, network, device);
        boolean cut = stored.startsWith("$2") && password.getBytes(StandardCharsets.UTF_8).length > 72;
        if (!cut && Passwords.needsRehash(stored)) users.rehashed(user, Passwords.hash(password));
        return new Verified(user, stored);
    }

    /** The password of somebody already logged in, asked again before something that matters. Guesses are limited. */
    boolean confirm(User user, String password, String address) {
        String name = "confirm:" + user.id();
        String network = Web.network(address);
        long wait = attempts.attempt(name, network, null);
        if (wait > 0) throw new TooManyAttempts(wait);
        String stored = user.passwordHash();
        if (stored == null || !Passwords.verify(password, stored)) {
            Audit.publish(events, new SecurityEvent.LoginFailed(Audit.clean(user.id()), "confirm", address));
            return false;
        }
        attempts.succeeded(name, network, null);
        return true;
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
}
