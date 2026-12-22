package io.github.b077as.summer.security;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TotpCodeTest {
    /** RFC 6238 appendix B, SHA-1; the last six of its eight digits. */
    @Test void theVectorsOfTheRfc() {
        byte[] secret = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        long[] seconds = {59, 1111111109, 1111111111, 1234567890, 2000000000, 20000000000L};
        String[] codes = {"287082", "081804", "050471", "005924", "279037", "353130"};
        for (int i = 0; i < seconds.length; i++) assertEquals(codes[i], Totp.code(secret, seconds[i] / 30), "at " + seconds[i]);
    }

    /** RFC 4648 section 10, without padding. */
    @Test void base32() {
        assertEquals("MZXW6YTBOI", Totp.base32("foobar".getBytes(StandardCharsets.US_ASCII)));
        assertEquals("MZXQ", Totp.base32("fo".getBytes(StandardCharsets.US_ASCII)));
    }
}
