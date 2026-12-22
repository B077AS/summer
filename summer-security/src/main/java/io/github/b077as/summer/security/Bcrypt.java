package io.github.b077as.summer.security;

import java.math.BigInteger;
import java.util.Arrays;

/** bcrypt ({@code $2a$}, {@code $2b$}, {@code $2y$}), so that existing password columns keep working. */
final class Bcrypt {
    private static final String ALPHABET = "./ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final int[] TEXT = words("OrpheanBeholderScryDoubt");

    /** Blowfish starts from the digits of pi: 18 round keys, then four boxes of 256. Computed, so nothing is retyped. */
    private static final class Pi {
        static final int[] WORDS = compute(18 + 4 * 256);

        private static int[] compute(int count) {
            int bits = count * 32 + 64;
            BigInteger pi = arctan(5, bits).shiftLeft(4).subtract(arctan(239, bits).shiftLeft(2));
            BigInteger fraction = pi.subtract(BigInteger.valueOf(3).shiftLeft(bits));
            int[] out = new int[count];
            for (int i = 0; i < count; i++) out[i] = fraction.shiftRight(bits - 32 * (i + 1)).intValue();
            return out;
        }

        private static BigInteger arctan(int x, int bits) {
            BigInteger square = BigInteger.valueOf((long) x * x);
            BigInteger power = BigInteger.ONE.shiftLeft(bits).divide(BigInteger.valueOf(x));
            BigInteger sum = BigInteger.ZERO;
            for (int k = 0; power.signum() != 0; k++) {
                BigInteger term = power.divide(BigInteger.valueOf(2 * k + 1));
                sum = k % 2 == 0 ? sum.add(term) : sum.subtract(term);
                power = power.divide(square);
            }
            return sum;
        }
    }

    private final int[] p = Arrays.copyOfRange(Pi.WORDS, 0, 18);
    private final int[] s = Arrays.copyOfRange(Pi.WORDS, 18, 18 + 4 * 256);

    private Bcrypt() { }

    /** The 23 byte hash. Only the first 72 bytes of a password count, the closing zero included. */
    static byte[] hash(byte[] password, byte[] salt, int cost) {
        if (cost < 4 || cost > 31 || salt.length != 16) throw new IllegalArgumentException("bcrypt parameters out of range");
        byte[] key = Arrays.copyOf(password, Math.min(password.length + 1, 72));
        Bcrypt b = new Bcrypt();
        b.expand(salt, key);
        byte[] none = new byte[16];
        for (long i = 0; i < 1L << cost; i++) {
            b.expand(none, key);
            b.expand(none, salt);
        }
        int[] text = TEXT.clone();
        for (int i = 0; i < 64; i++) {
            for (int at = 0; at < text.length; at += 2) b.encrypt(text, at);
        }
        byte[] out = new byte[24];
        for (int i = 0; i < 24; i++) out[i] = (byte) (text[i / 4] >>> (24 - 8 * (i % 4)));
        return Arrays.copyOf(out, 23);
    }

    private void expand(byte[] salt, byte[] key) {
        int[] position = {0};
        for (int i = 0; i < p.length; i++) p[i] ^= next(key, position);
        int[] block = new int[2];
        position[0] = 0;
        for (int[] table : new int[][]{p, s}) {
            for (int i = 0; i < table.length; i += 2) {
                block[0] ^= next(salt, position);
                block[1] ^= next(salt, position);
                encrypt(block, 0);
                table[i] = block[0];
                table[i + 1] = block[1];
            }
        }
    }

    private static int next(byte[] data, int[] position) {
        int word = 0;
        for (int i = 0; i < 4; i++) {
            word = word << 8 | data[position[0]] & 0xff;
            position[0] = (position[0] + 1) % data.length;
        }
        return word;
    }

    private void encrypt(int[] block, int at) {
        int left = block[at] ^ p[0];
        int right = block[at + 1];
        for (int i = 1; i <= 16; i += 2) {
            right ^= f(left) ^ p[i];
            left ^= f(right) ^ p[i + 1];
        }
        block[at] = right ^ p[17];
        block[at + 1] = left;
    }

    private int f(int x) {
        return (s[x >>> 24] + s[256 | (x >>> 16 & 0xff)] ^ s[512 | (x >>> 8 & 0xff)]) + s[768 | (x & 0xff)];
    }

    private static int[] words(String text) {
        int[] out = new int[text.length() / 4];
        for (int i = 0; i < text.length(); i++) out[i / 4] = out[i / 4] << 8 | text.charAt(i);
        return out;
    }

    /** bcrypt's own base64: another alphabet, no padding. */
    static String encode(byte[] data) {
        StringBuilder out = new StringBuilder();
        int buffer = 0;
        int bits = 0;
        for (byte b : data) {
            buffer = buffer << 8 | b & 0xff;
            bits += 8;
            while (bits >= 6) {
                bits -= 6;
                out.append(ALPHABET.charAt(buffer >>> bits & 63));
            }
        }
        if (bits > 0) out.append(ALPHABET.charAt(buffer << (6 - bits) & 63));
        return out.toString();
    }

    static byte[] decode(String text, int length) {
        byte[] out = new byte[length];
        int buffer = 0;
        int bits = 0;
        int at = 0;
        for (int i = 0; i < text.length() && at < length; i++) {
            int value = ALPHABET.indexOf(text.charAt(i));
            if (value < 0) throw new IllegalArgumentException("not bcrypt's base64");
            buffer = buffer << 6 | value;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out[at++] = (byte) (buffer >>> bits);
            }
        }
        if (at != length) throw new IllegalArgumentException("too short for bcrypt");
        return out;
    }
}
