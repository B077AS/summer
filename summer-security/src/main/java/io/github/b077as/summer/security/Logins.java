package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.PostInit;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.web.Unauthorized;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The one place a password is checked, whichever way it arrived: the limits on guessing, the same answer in the same time
 * for a wrong login and a wrong password, and the events.
 */
@Component
@Use(Stores.OfLogins.class)
public class Logins {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final int MAX_LOGIN = 256;
    /** Accents, and what cannot be seen. */
    private static final Pattern MARKS = Pattern.compile("[\\p{M}\\p{C}]+");

    /** Verified against when there is no such user, so that the answer takes as long. Nothing matches it. */
    private static final String DECOY = "$argon2id$v=19$m=19456,t=2,p=1$" + "A".repeat(22) + "$" + "A".repeat(43);

    private final UserStore users;
    private final LoginAttempts attempts;
    private final Events events;
    private final boolean bcrypt;
    private volatile boolean bcryptSeen;
    private final HashTimes times = new HashTimes();

    public Logins(UserStore users, LoginAttempts attempts, Events events, @Config("security.login.bcrypt") @Default("true") boolean bcrypt) {
        this.users = users;
        this.attempts = attempts;
        this.events = events;
        this.bcrypt = bcrypt;
    }

    @PostInit
    public void warmUp() {
        // bcrypt once, aside: from the first login on, a failure takes as long as the slower of the two kinds of hash
        if (!bcrypt) return;
        Thread.ofVirtual().name("summer-security-timing").start(() -> {
            String hash = Passwords.bcrypt("y");
            long started = System.nanoTime();
            Passwords.verify("x", hash);
            times.took(hash, System.nanoTime() - started);
        });
    }

    /**
     * What a login counts under. A database may well find "ann" for "\u00c0nn" or full-width letters (MySQL does unless told
     * otherwise), and each such spelling would come with tries of its own.
     */
    static String key(String login) {
        String plain = MARKS.matcher(Normalizer.normalize(login.strip(), Normalizer.Form.NFKD)).replaceAll("");
        plain = plain.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);   // both ways: "\u00df" and "ss" are the same in capitals
        plain = plain.replace("\u00e6", "ae").replace("\u0153", "oe").replace("\u00f8", "o").replace("\u0111", "d").replace("\u0142", "l").strip();
        return plain.length() <= MAX_LOGIN ? plain : Secrets.sha256(plain);
    }

    /** Starts with what {@link #key} takes out, so nobody can use up these tries by typing a login. */
    static String confirmKey(String userId) { return "\u0001confirm:" + userId; }

    /** @param hash what the password was verified against: not to be read again, since it may have changed by then */
    record Verified(User user, String hash, String password) {
        @Override public String toString() { return "Verified[" + user.id() + "]"; }
    }

    /**
     * Whether the password is still the one that was verified. Ask after storing the session or token, and take that back if
     * not: whoever changes a password ends all logins after saving it, and would miss one stored just after that.
     */
    boolean still(Verified verified) {
        String now = users.byId(verified.user.id()).map(User::passwordHash).orElse(null);
        if (now == null) return false;
        // another login may have moved the same password to a new hash meanwhile
        return now.equals(verified.hash) || verified.password != null && Passwords.verify(verified.password, now);
    }

    /** The user these belong to. {@code device} is the hash of a device cookie, or null. */
    Verified check(String login, String password, String address, String device, String method) {
        // nothing this long is a login or a password, and neither should be kept or hashed
        if (login.length() > MAX_LOGIN || password.length() > Passwords.MAX_PASSWORD) throw new Unauthorized("wrong login or password");
        String name = login.strip().toLowerCase(Locale.ROOT);
        String counted = key(login);
        String network = Web.network(address);
        long wait = attempts.attempt(counted, network, device);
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
        // a database may find this user under spellings that key() does not take for one, such as the digits of another script:
        // those share one more count, and what is past it is answered like a wrong password
        String other = user == null || login.chars().allMatch(c -> c < 0x80) ? null : "\u0001login:" + user.id();
        boolean spent = other != null && attempts.attempt(other, network, device) > 0;
        boolean right = Passwords.verify(password, stored != null ? stored : DECOY) && !spent;
        times.took(stored != null ? stored : DECOY, System.nanoTime() - started);
        if (stored == null || !right) {
            pad(started);
            Audit.publish(events, new SecurityEvent.LoginFailed(Audit.clean(name), method, address));
            throw new Unauthorized("wrong login or password");
        }
        attempts.succeeded(counted, network, device);
        if (other != null) attempts.succeeded(other, network, device);
        boolean cut = stored.startsWith("$2") && password.getBytes(StandardCharsets.UTF_8).length > 72;
        return !cut && Passwords.needsRehash(stored) ? rehash(user, stored, password) : new Verified(user, stored, password);
    }

    private Verified rehash(User user, String stored, String password) {
        String better = Passwords.hash(password);
        // hashing takes a while: a password changed since then must not be replaced by the old one
        String now = users.byId(user.id()).map(User::passwordHash).orElse(null);
        if (!stored.equals(now)) return new Verified(user, stored, password);
        users.rehashed(user, better);
        User moved = users.byId(user.id()).orElse(null);   // as it is now, if the application saved it
        return moved != null && better.equals(moved.passwordHash()) ? new Verified(moved, better, password) : new Verified(user, stored, password);
    }

    /** The password of somebody already logged in, asked again before something that matters. Guesses are limited. */
    boolean confirm(User user, String password, String address) {
        String name = confirmKey(user.id());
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


    /**
     * An unknown login is checked against an argon2id decoy, a known one against whatever it has, bcrypt included. Failures
     * all wait until the slower of the two would be done, so the time does not tell which logins exist.
     */
    private void pad(long started) {
        long left = started + times.longest() - System.nanoTime();
        if (left <= 0) return;
        try {
            Thread.sleep(Duration.ofNanos(left));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
