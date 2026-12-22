package io.github.b077as.summer.security;

import java.util.Optional;
import java.util.Locale;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.HttpError;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Passwords. Store what {@link #hash} returns in one column; {@link #verify} reads the algorithm and its settings from it.
 *
 * <pre>{@code
 * String stored = Passwords.hash("correct horse");          // argon2id
 * boolean right = Passwords.verify("correct horse", stored); // argon2id or bcrypt
 * }</pre>
 *
 * Hashing is slow and hungry on purpose, so only a few run at a time; a flood of logins waits, then gets a 503.
 */
public final class Passwords {
    // OWASP's minimum for argon2id: 19 MiB, 2 passes, 1 lane
    private static final int MEMORY = 19 * 1024;
    private static final int PASSES = 2;
    private static final int LANES = 1;
    private static final int BCRYPT_COST = 12;
    // what a stored hash may ask for: a tampered row must not be able to take the server's memory or time
    private static final int MAX_MEMORY = 256 * 1024;
    private static final int MAX_PASSES = 10;
    private static final int MAX_LANES = 8;
    private static final int MAX_BCRYPT_COST = 15;
    static final int MAX_PASSWORD = 1024;

    private static final Pattern ARGON = Pattern.compile(
            "\\$argon2id\\$v=19\\$m=(\\d{1,7}),t=(\\d{1,3}),p=(\\d{1,3})\\$([A-Za-z0-9+/]{11,86})\\$([A-Za-z0-9+/]{16,86})");
    private static final Pattern BCRYPT = Pattern.compile("\\$2[aby]\\$(\\d\\d)\\$([./A-Za-z0-9]{22})([./A-Za-z0-9]{31})");
    private static final SecureRandom RANDOM = new SecureRandom();
    static final Semaphore RUNNING = new Semaphore(Math.max(1, Runtime.getRuntime().availableProcessors() / 2), true);
    static volatile long patienceMillis = 10_000;

    private Passwords() { }

    /** A new argon2id hash. */
    public static String hash(String password) {
        byte[] salt = random(16);
        byte[] hash = limited(() -> Argon2id.hash(bytes(password), salt, new byte[0], new byte[0], MEMORY, PASSES, LANES, 32));
        Base64.Encoder base64 = Base64.getEncoder().withoutPadding();
        return "$argon2id$v=19$m=" + MEMORY + ",t=" + PASSES + ",p=" + LANES + "$" + base64.encodeToString(salt)
                + "$" + base64.encodeToString(hash);
    }

    /**
     * Why a password someone is choosing should not be accepted, or empty when it will do: at least 8 characters (15 is
     * better; ask for that yourself), not one of the 10,000 most common, and not built around a word of the context, such
     * as the name of the site or of the user. No rules about digits or symbols: they make worse passwords.
     */
    public static Optional<String> weakness(String password, String... context) {
        if (password.codePointCount(0, password.length()) < 8) return Optional.of("use at least 8 characters");
        if (password.length() > MAX_PASSWORD) return Optional.of("use at most " + MAX_PASSWORD + " characters");
        String lower = password.toLowerCase(Locale.ROOT);
        if (CommonPasswords.ALL.contains(lower)) return Optional.of("this password is too common");
        for (String word : context) {
            if (word != null && word.length() >= 4 && lower.contains(word.toLowerCase(Locale.ROOT))) {
                return Optional.of("do not build the password around " + word);
            }
        }
        return Optional.empty();
    }

    /** A new bcrypt hash, for a column other software reads too. bcrypt ignores what comes after 72 bytes, so more is refused. */
    public static String bcrypt(String password) {
        byte[] bytes = bytes(password);
        if (bytes.length > 72) throw new IllegalArgumentException("bcrypt takes 72 bytes of password at most");
        byte[] salt = random(16);
        byte[] hash = limited(() -> Bcrypt.hash(bytes, salt, BCRYPT_COST));
        return "$2b$" + BCRYPT_COST + "$" + Bcrypt.encode(salt) + Bcrypt.encode(hash);
    }

    /** Whether the password is the one {@code stored} was made from. False for a hash of a kind it cannot read. */
    public static boolean verify(String password, String stored) {
        if (password == null || stored == null || password.length() > MAX_PASSWORD) return false;
        Matcher m = ARGON.matcher(stored);
        if (m.matches()) {
            int memory = Integer.parseInt(m.group(1));
            int passes = Integer.parseInt(m.group(2));
            int lanes = Integer.parseInt(m.group(3));
            if (memory > MAX_MEMORY || passes < 1 || passes > MAX_PASSES || lanes < 1 || lanes > MAX_LANES || memory < 8 * lanes) return false;
            byte[] salt;
            byte[] expected;
            try {
                salt = Base64.getDecoder().decode(m.group(4));
                expected = Base64.getDecoder().decode(m.group(5));
            } catch (IllegalArgumentException broken) {
                return false;
            }
            return MessageDigest.isEqual(expected, limited(() ->
                    Argon2id.hash(bytes(password), salt, new byte[0], new byte[0], memory, passes, lanes, expected.length)));
        }
        m = BCRYPT.matcher(stored);
        if (!m.matches()) return false;
        int cost = Integer.parseInt(m.group(1));
        if (cost < 4 || cost > MAX_BCRYPT_COST) return false;
        byte[] salt = Bcrypt.decode(m.group(2), 16);
        byte[] expected = Bcrypt.decode(m.group(3), 23);
        return MessageDigest.isEqual(expected, limited(() -> Bcrypt.hash(bytes(password), salt, cost)));
    }

    /** True for a hash made with another algorithm or weaker settings than {@link #hash} uses now. */
    public static boolean needsRehash(String stored) {
        Matcher m = ARGON.matcher(stored);
        return !m.matches() || Integer.parseInt(m.group(1)) < MEMORY || Integer.parseInt(m.group(2)) < PASSES;
    }

    private static byte[] bytes(String password) {
        if (password.length() > MAX_PASSWORD) throw new IllegalArgumentException("a password of more than " + MAX_PASSWORD + " characters");
        return password.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] random(int length) {
        byte[] out = new byte[length];
        RANDOM.nextBytes(out);
        return out;
    }

    private static byte[] limited(java.util.function.Supplier<byte[]> work) {
        try {
            if (!RUNNING.tryAcquire(patienceMillis, TimeUnit.MILLISECONDS)) {
                throw new HttpError(Status.SERVICE_UNAVAILABLE, "too many logins at once, try again");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HttpError(Status.SERVICE_UNAVAILABLE, "interrupted");
        }
        try {
            return work.get();
        } finally {
            RUNNING.release();
        }
    }
}
