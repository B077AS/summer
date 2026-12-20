package io.github.b077as.summer.http;

/** Character classes from RFC 9110 / 9112, as lookup tables. */
final class HeaderChars {
    private static final boolean[] TOKEN = new boolean[128];
    static {
        String specials = "!#$%&'*+-.^_`|~";
        for (int c = '0'; c <= '9'; c++) TOKEN[c] = true;
        for (int c = 'a'; c <= 'z'; c++) TOKEN[c] = true;
        for (int c = 'A'; c <= 'Z'; c++) TOKEN[c] = true;
        for (int i = 0; i < specials.length(); i++) TOKEN[specials.charAt(i)] = true;
    }

    /** tchar: the characters allowed in a method or a header name. */
    static boolean isTokenChar(int c) { return c >= 0 && c < 128 && TOKEN[c]; }

    /** field-vchar plus SP/HT: what may appear inside a header value (obs-text 0x80..0xFF tolerated as opaque bytes). */
    static boolean isValueByte(int b) { b &= 0xFF; return b == '\t' || (b >= 0x20 && b != 0x7F); }

    private HeaderChars() {}
}
