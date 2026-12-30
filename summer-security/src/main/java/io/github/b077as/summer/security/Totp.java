package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Provider;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.web.Conflict;
import io.github.b077as.summer.web.Unauthorized;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code @Use(Totp.class)}: a second factor, the codes of an authenticator app (RFC 6238), with recovery codes. It needs a
 * {@link SecondFactorStore} and {@code security.totp.key}, 32 random bytes in Base64, which encrypts the stored secrets.
 * The application writes the routes:
 *
 * <pre>{@code
 * @Post("/2fa/setup")
 * Totp.Setup setup(Form f) {
 *     return totp.begin(f.field("password").orElse(""));
 * }
 *
 * // the recovery codes, shown once
 * @Post("/2fa/confirm")
 * List<String> confirm(Form f) {
 *     return totp.confirm(f.field("code").orElse(""));
 * }
 *
 * @Post("/2fa/off")
 * void off(Form f) {
 *     totp.disable(f.field("password").orElse(""), f.field("code").orElse(""));
 * }
 * }</pre>
 *
 * With one enrolled, a form login gives no session before {@code POST /login/code}, {@code /token} needs {@code code}, and
 * HTTP Basic is refused. API keys, client certificates and outside identity providers are not asked.
 * <p>
 * {@code security.totp.required=true} lets a user without one reach only {@code security.totp.enrol-paths}
 * ({@code /2fa,/2fa/setup,/2fa/confirm}, compared exactly), and {@code security.totp.enrol-page} ({@code /2fa}) is where a
 * browser goes after logging in.
 */
@Component
@Use({Security.class, Sessions.class, Users.class, Logins.class, Stores.OfSecondFactors.class})
public class Totp {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final int PERIOD = 30;
    private static final int DIGITS = 6;
    private static final int RECOVERY_CODES = 10;
    private static final int GUESSES = 10;
    private static final Duration GUESS_WINDOW = Duration.ofMinutes(15);
    private static final Duration PENDING = Duration.ofMinutes(5);
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    private final SecondFactorStore store;
    private final Users users;
    private final Logins logins;
    private final RateLimiter limits;
    private final Events events;
    private final Provider<Sessions> sessions;
    private final SecretKeySpec encryption;
    private final SecretKeySpec signing;
    private final String issuer;
    private final boolean required;
    private final List<String> enrolPaths;
    private final String enrolPage;
    private final SecureRandom random = new SecureRandom();

    public Totp(SecondFactorStore store, Users users, Logins logins, RateLimiter limits, Events events,
                Provider<Sessions> sessions,
                @Config("security.totp.key") @Default("") String key,
                @Config("security.totp.issuer") @Default("Summer") String issuer,
                @Config("security.totp.required") @Default("false") boolean required,
                @Config("security.totp.enrol-paths") @Default("/2fa,/2fa/setup,/2fa/confirm") List<String> enrolPaths,
                @Config("security.totp.enrol-page") @Default("/2fa") String enrolPage) {
        this.store = store;
        this.users = users;
        this.logins = logins;
        this.limits = limits;
        this.events = events;
        this.sessions = sessions;
        byte[] master;
        try {
            master = Base64.getDecoder().decode(key.strip());
        } catch (IllegalArgumentException e) {
            master = new byte[0];
        }
        if (master.length != 32) {
            throw new IllegalArgumentException("security.totp.key is 32 random bytes in Base64, such as from: openssl rand -base64 32");
        }
        // one configured key, two uses: each gets its own
        this.encryption = new SecretKeySpec(hmac("HmacSHA256", master, "summer totp encryption".getBytes(StandardCharsets.UTF_8)), "AES");
        this.signing = new SecretKeySpec(hmac("HmacSHA256", master, "summer pending login".getBytes(StandardCharsets.UTF_8)), "HmacSHA256");
        this.issuer = issuer;
        this.required = required;
        this.enrolPaths = List.copyOf(enrolPaths);
        this.enrolPage = enrolPage;
    }

    @io.github.b077as.summer.core.Setup     // "Setup" alone is the record below
    public void report() {
        LOG.log(System.Logger.Level.INFO, "security: second factor " + (required ? "required of every user" : "for users who enrol"));
    }

    /** What an authenticator app needs: {@code uri} is the text of the QR code, {@code secret} is for typing it in. */
    public record Setup(String secret, String uri) {
        @Override public String toString() { return "Setup[hidden]"; }
    }

    // ------------------------------------------------------------------ the current user's factor

    public boolean enrolled(String userId) {
        return store.get(userId).filter(SecondFactorStore.Factor::confirmed).isPresent();
    }

    /** A new secret for the current user, not in force before {@link #confirm}. */
    public Setup begin(String password) {
        User user = again(password);
        if (enrolled(user.id())) throw new Conflict("a second factor is set up already: turn it off first");
        byte[] secret = new byte[20];
        random.nextBytes(secret);
        store.put(user.id(), new SecondFactorStore.Factor(encrypt(secret, user.id()), false, 0, Set.of()));
        String text = base32(secret);
        String label = encode(issuer) + ":" + encode(user.id());
        return new Setup(text, "otpauth://totp/" + label + "?secret=" + text + "&issuer=" + encode(issuer)
                + "&algorithm=SHA1&digits=" + DIGITS + "&period=" + PERIOD);
    }

    /**
     * Puts the factor in force once a code shows the app has the secret, ends the user's other sessions and returns the
     * recovery codes: each logs in once in place of a code, and they are not shown again.
     */
    public List<String> confirm(String code) {
        String userId = Auth.id();
        limit(userId);
        SecondFactorStore.Factor factor = store.get(userId).filter(f -> !f.confirmed())
                .orElseThrow(() -> new Conflict("there is nothing to confirm"));
        long step = matching(decrypt(factor.secret(), userId), digits(code));
        // of two at once, only one goes on: the other's recovery codes would be shown and not kept
        if (step < 0 || !store.use(userId, step)) throw new Unauthorized("wrong code");
        List<String> codes = new ArrayList<>(RECOVERY_CODES);
        for (int i = 0; i < RECOVERY_CODES; i++) {
            byte[] bytes = new byte[16];
            random.nextBytes(bytes);
            codes.add(base32(bytes));
        }
        store.put(userId, new SecondFactorStore.Factor(factor.secret(), true, step,
                codes.stream().map(Secrets::sha256).collect(Collectors.toSet())));
        Audit.publish(events, new SecurityEvent.FactorEnrolled(userId));
        sessions.get().credentialsChanged(userId);
        return codes;
    }

    /** Turns the current user's second factor off: their password and a code, or a recovery code. */
    public void disable(String password, String code) {
        User user = again(password);
        if (!verify(user.id(), code)) throw new Unauthorized("wrong code");
        store.remove(user.id());
        Audit.publish(events, new SecurityEvent.FactorRemoved(user.id()));
        sessions.get().credentialsChanged(user.id());
    }

    /**
     * For an administrator, when a user has lost both the app and the recovery codes. Check who is asking as carefully as at
     * sign-up: this is the way round the second factor. Ends every session of the user.
     */
    public void remove(String userId) {
        store.remove(userId);
        Audit.publish(events, new SecurityEvent.FactorRemoved(userId));
        users.logoutAll(userId);
    }

    private User again(String password) {
        User user = users.byId(Auth.id()).orElseThrow(() -> new Unauthorized("login required"));
        if (!logins.confirm(user, password, sessions.get().address())) throw new Unauthorized("wrong password");
        return user;
    }

    // ------------------------------------------------------------------ for the ways of logging in

    boolean required() { return required; }

    String enrolPage() { return enrolPage; }

    /** Exactly as sent: an odd spelling of an enrolment path is simply not one. */
    boolean enrolPath(String rawPath) { return enrolPaths.contains(rawPath); }

    /** A code of this moment or a recovery code, each good once. Guesses are limited for the account as a whole. */
    boolean verify(String userId, String code) {
        limit(userId);
        SecondFactorStore.Factor factor = store.get(userId).filter(SecondFactorStore.Factor::confirmed).orElse(null);
        if (factor == null || code == null || code.length() > 64) return false;
        String typed = code.replace(" ", "").replace("-", "").toUpperCase(Locale.ROOT);
        if (typed.length() == DIGITS) {
            long step = matching(decrypt(factor.secret(), userId), digits(typed));
            return step >= 0 && store.use(userId, step);
        }
        if (!store.spend(userId, Secrets.sha256(typed))) return false;
        Audit.publish(events, new SecurityEvent.RecoveryCodeUsed(userId));
        return true;
    }

    private void limit(String userId) { limits.check("totp:" + userId, GUESSES, GUESS_WINDOW); }

    /** Proof, for the next five minutes and for this browser, that the password was right. It opens nothing by itself. */
    String pending(User user, boolean stay) {
        long until = System.currentTimeMillis() + PENDING.toMillis();
        String body = Base64.getUrlEncoder().withoutPadding().encodeToString(user.id().getBytes(StandardCharsets.UTF_8))
                + "." + until + "." + (stay ? 1 : 0);
        return body + "." + sign(body, user);
    }

    record Pending(User user, boolean stay) { }

    /** What {@link #pending} made, or null: forged, expired, or the password has changed since. */
    Pending pending(String cookie) {
        if (cookie == null || cookie.length() > 1024) return null;
        String[] parts = cookie.split("\\.", -1);
        if (parts.length != 4) return null;
        try {
            if (Long.parseLong(parts[1]) < System.currentTimeMillis()) return null;
            String id = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            User user = users.byId(id).orElse(null);
            if (user == null) return null;
            String body = parts[0] + "." + parts[1] + "." + parts[2];
            boolean signed = MessageDigest.isEqual(sign(body, user).getBytes(StandardCharsets.US_ASCII),
                    parts[3].getBytes(StandardCharsets.US_ASCII));
            return signed ? new Pending(user, parts[2].equals("1")) : null;
        } catch (IllegalArgumentException odd) {
            return null;
        }
    }

    private String sign(String body, User user) {
        byte[] text = (body + "." + user.passwordHash()).getBytes(StandardCharsets.UTF_8);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hmac("HmacSHA256", signing.getEncoded(), text));
    }

    // ------------------------------------------------------------------ RFC 6238

    /** The time step, this one or a neighbour, whose code this is; -1 when none. */
    private static long matching(byte[] secret, String code) {
        if (code == null) return -1;
        long now = System.currentTimeMillis() / 1000 / PERIOD;
        long found = -1;
        for (long step = now - 1; step <= now + 1; step++) {
            if (MessageDigest.isEqual(code(secret, step).getBytes(StandardCharsets.US_ASCII), code.getBytes(StandardCharsets.US_ASCII))) {
                found = step;
            }
        }
        return found;
    }

    static String code(byte[] secret, long step) {
        byte[] mac = hmac("HmacSHA1", secret, ByteBuffer.allocate(8).putLong(step).array());
        int at = mac[mac.length - 1] & 0xf;
        int number = (ByteBuffer.wrap(mac, at, 4).getInt() & 0x7fffffff) % 1_000_000;
        String digits = Integer.toString(number);
        return "0".repeat(DIGITS - digits.length()) + digits;
    }

    private static String digits(String code) {
        if (code == null) return null;
        String typed = code.replace(" ", "");
        return typed.length() == DIGITS && typed.chars().allMatch(c -> c >= '0' && c <= '9') ? typed : null;
    }

    static String base32(byte[] bytes) {
        StringBuilder out = new StringBuilder();
        int bits = 0;
        int held = 0;
        for (byte b : bytes) {
            held = held << 8 | b & 0xff;
            bits += 8;
            while (bits >= 5) {
                bits -= 5;
                out.append(BASE32.charAt(held >> bits & 31));
            }
        }
        if (bits > 0) out.append(BASE32.charAt(held << (5 - bits) & 31));
        return out.toString();
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static byte[] hmac(String algorithm, byte[] key, byte[] text) {
        try {
            Mac mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(key, algorithm));
            return mac.doFinal(text);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- the secret at rest; the user id is bound in, so that a row copied to another user does not open

    private String encrypt(byte[] secret, String userId) {
        byte[] iv = new byte[12];
        random.nextBytes(iv);
        byte[] sealed = cipher(Cipher.ENCRYPT_MODE, iv, secret, userId);
        byte[] out = Arrays.copyOf(iv, iv.length + sealed.length);
        System.arraycopy(sealed, 0, out, iv.length, sealed.length);
        return Base64.getEncoder().encodeToString(out);
    }

    private byte[] decrypt(String stored, String userId) {
        byte[] all = Base64.getDecoder().decode(stored);
        return cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(all, 12), Arrays.copyOfRange(all, 12, all.length), userId);
    }

    private byte[] cipher(int mode, byte[] iv, byte[] input, String userId) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, encryption, new GCMParameterSpec(128, iv));
            cipher.updateAAD(userId.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("security: a stored second factor cannot be read: was security.totp.key changed?", e);
        }
    }
}
