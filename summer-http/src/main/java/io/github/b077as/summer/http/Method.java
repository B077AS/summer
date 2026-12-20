package io.github.b077as.summer.http;

/**
 * The request methods the engine accepts. Anything else is answered with {@code 501} (so {@code CONNECT} and
 * {@code TRACE} are off by design: nobody in your apps needs them, and {@code TRACE} is a classic cross-site tracing vector).
 */
public enum Method {
    GET, HEAD, POST, PUT, DELETE, PATCH, OPTIONS;

    static Method parse(byte[] b, int off, int len) {
        return switch (len) {
            case 3 -> eq(b, off, "GET") ? GET : eq(b, off, "PUT") ? PUT : null;
            case 4 -> eq(b, off, "POST") ? POST : eq(b, off, "HEAD") ? HEAD : null;
            case 5 -> eq(b, off, "PATCH") ? PATCH : null;
            case 6 -> eq(b, off, "DELETE") ? DELETE : null;
            case 7 -> eq(b, off, "OPTIONS") ? OPTIONS : null;
            default -> null;
        };
    }

    private static boolean eq(byte[] b, int off, String s) {
        for (int i = 0; i < s.length(); i++) if (b[off + i] != s.charAt(i)) return false;
        return true;
    }
}
