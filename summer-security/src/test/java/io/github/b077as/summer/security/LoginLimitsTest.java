package io.github.b077as.summer.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginLimitsTest {
    /** Failures for unknown logins are all argon2id: they must not make us forget how long bcrypt takes. */
    @Test void quickHashesDoNotShortenTheWaitForSlowOnes() {
        var times = new HashTimes();
        String bcrypt = "$2b$12$" + "a".repeat(53);
        String argon = "$argon2id$v=19$m=19456,t=2,p=1$" + "a".repeat(22) + "$" + "a".repeat(43);
        times.took(bcrypt, 300);
        for (int i = 0; i < 10_000; i++) times.took(argon, 50);
        assertEquals(300, times.longest());
        // a stall is still forgotten, by checks of its own kind
        times.took(bcrypt, 100_000);
        for (int i = 0; i < 2_000; i++) times.took(bcrypt.replace("$2b$", "$2y$"), 300);
        assertTrue(times.longest() < 400, String.valueOf(times.longest()));
        for (int i = 0; i < 1_000; i++) times.took("$argon2id$v=19$m=" + i + ",t=2,p=1$x$y", 1);
        assertTrue(times.kinds() <= 32);
        times.took(argon, Long.MAX_VALUE);
        assertEquals(2_000_000_000L, times.longest());
    }

    /** A database may take these for the same login, so the limits on guessing do too. */
    @Test void spellingsThatMayFindTheSameAccountCountAsOne() {
        for (String same : new String[] {"ann", " ANN ", "ànn", "a\u0300nn", "\uff41nn", "a\u00adnn", "a\u200bnn", "a\0nn"}) {
            assertEquals("ann", Logins.key(same), same);
        }
        assertEquals(Logins.key("strasse"), Logins.key("stra\u00dfe"));
        assertEquals(Logins.key("oeaeod"), Logins.key("\u0153\u00e6\u00f8\u0111"));
        assertNotEquals(Logins.key("ann"), Logins.key("anna"));
        assertNotEquals(Logins.key("иван"), Logins.key("петр"));
        assertTrue(Logins.key("\ufdfa".repeat(256)).length() <= 256, "what is kept stays short");
        assertNotEquals(Logins.key("\u0001confirm:ann"), Logins.confirmKey("ann"), "nothing typed is the key of a confirmation");
        assertNotEquals(Logins.key("confirm:ann"), Logins.confirmKey("ann"));
    }

    @Test void aFloodOfOthersDoesNotForgetALockedLogin() {
        var attempts = MemoryLoginAttempts.sized(2, 1_000);
        for (int i = 0; i < 40; i++) assertEquals(0, attempts.attempt("ann", "10.0.0." + i, null));
        assertTrue(attempts.attempt("ann", "10.0.1.1", null) > 0);
        for (int i = 0; i < 20_000; i++) attempts.attempt("x" + i, "10.1." + i / 250 + "." + i % 250, null);
        assertTrue(attempts.size() <= 1_010, String.valueOf(attempts.size()));
        assertTrue(attempts.attempt("ann", "10.0.1.2", null) > 0, "still locked");
    }
}
