package io.github.b077as.summer.security;

import io.github.b077as.summer.web.HttpError;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Our hashing against the RFC's vector and, on random input, against BouncyCastle. */
class PasswordsTest {
    private static byte[] filled(int length, int value) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    @Test void theVectorOfRfc9106() {
        byte[] tag = Argon2id.hash(filled(32, 1), filled(16, 2), filled(8, 3), filled(12, 4), 32, 3, 4, 32);
        assertEquals("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659", HexFormat.of().formatHex(tag));
    }

    @Test void blake2bAgreesWithBouncyCastle() {
        Random random = new Random(1);
        for (int size : new int[]{0, 1, 63, 64, 127, 128, 129, 256, 1000}) {
            byte[] data = new byte[size];
            random.nextBytes(data);
            for (int length : new int[]{1, 32, 64}) {
                var digest = new org.bouncycastle.crypto.digests.Blake2bDigest(length * 8);
                digest.update(data, 0, data.length);
                byte[] expected = new byte[length];
                digest.doFinal(expected, 0);
                assertArrayEquals(expected, Blake2b.hash(length, data), size + " " + length);
            }
        }
    }

    @Test void argon2idAgreesWithBouncyCastle() {
        Random random = new Random(2);
        for (int i = 0; i < 60; i++) {
            byte[] password = new byte[random.nextInt(200)];
            byte[] salt = new byte[8 + random.nextInt(30)];
            random.nextBytes(password);
            random.nextBytes(salt);
            int lanes = 1 + random.nextInt(4);
            // some above 512 KiB per lane, where one block of addresses is not enough for a segment
            int memory = 8 * lanes + random.nextInt(i % 10 == 0 ? 4000 : 200);
            int passes = 1 + random.nextInt(3);
            int length = 4 + random.nextInt(150);
            var generator = new Argon2BytesGenerator();
            generator.init(new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withSalt(salt).withMemoryAsKB(memory).withIterations(passes).withParallelism(lanes).build());
            byte[] expected = new byte[length];
            generator.generateBytes(password, expected);
            assertArrayEquals(expected, Argon2id.hash(password, salt, new byte[0], new byte[0], memory, passes, lanes, length),
                    "case " + i + ": m=" + memory + " t=" + passes + " p=" + lanes + " T=" + length);
        }
    }

    @Test void bcryptAgreesWithBouncyCastle() {
        Random random = new Random(3);
        for (int i = 0; i < 40; i++) {
            StringBuilder password = new StringBuilder();
            for (int n = random.nextInt(90); n > 0; n--) password.append((char) (1 + random.nextInt(i % 2 == 0 ? 126 : 500)));
            byte[] salt = new byte[16];
            random.nextBytes(salt);
            // BouncyCastle's $2y$ takes the password as UTF-8 and counts 72 bytes of it, as we do
            String theirs = OpenBSDBCrypt.generate("2y", password.toString().toCharArray(), salt, 4);
            assertTrue(Passwords.verify(password.toString(), theirs), "case " + i);
            assertFalse(Passwords.verify("x" + password, theirs), "case " + i);
        }
    }

    @Test void hashAndVerify() {
        String argon = Passwords.hash("correct horse");
        String bcrypt = Passwords.bcrypt("correct horse");
        for (String stored : new String[]{argon, bcrypt}) {
            assertTrue(Passwords.verify("correct horse", stored), stored);
            assertFalse(Passwords.verify("correct horsf", stored), stored);
            assertFalse(Passwords.verify("", stored), stored);
        }
        assertFalse(Passwords.needsRehash(argon));
        assertTrue(Passwords.needsRehash(bcrypt));
        assertTrue(OpenBSDBCrypt.checkPassword(bcrypt, "correct horse".toCharArray()));
        assertFalse(MessageDigest.isEqual(argon.getBytes(StandardCharsets.UTF_8), Passwords.hash("correct horse").getBytes(StandardCharsets.UTF_8)));
    }

    @Test void aStoredHashCannotAskForTooMuch() {
        String salt = "c2FsdHNhbHRzYWx0";
        String tag = "aGFzaGhhc2hoYXNoaGFzaGhhc2hoYXNo";
        for (String stored : new String[]{"$argon2id$v=19$m=9999999,t=2,p=1$" + salt + "$" + tag,
                "$argon2id$v=19$m=19456,t=999,p=1$" + salt + "$" + tag, "$argon2id$v=19$m=19456,t=2,p=200$" + salt + "$" + tag,
                "$2b$31$" + ".".repeat(53), "$2b$99$" + ".".repeat(53), "plaintext", "", "$argon2i$v=19$m=64,t=1,p=1$" + salt + "$" + tag}) {
            assertFalse(Passwords.verify("plaintext", stored), stored);
        }
        assertFalse(Passwords.verify("a".repeat(5000), Passwords.hash("a")));
        assertThrows(IllegalArgumentException.class, () -> Passwords.bcrypt("a".repeat(73)));
    }

    @Test void onlyAFewHashAtOnce() throws Exception {
        int permits = Passwords.RUNNING.drainPermits();
        long patience = Passwords.patienceMillis;
        try {
            Passwords.patienceMillis = 20;
            assertEquals(503, assertThrows(HttpError.class, () -> Passwords.hash("x")).status().code());
        } finally {
            Passwords.patienceMillis = patience;
            Passwords.RUNNING.release(permits);
        }
    }
}
