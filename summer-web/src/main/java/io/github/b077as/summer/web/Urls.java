package io.github.b077as.summer.web;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Strict percent-decoding: a bad escape or bad UTF-8 is a 400, never a guess. */
final class Urls {
    /** Values of a form, those of one name counted each. */
    static final int MAX_PAIRS = 10_000;

    private Urls() { }

    static String decode(String s, boolean plusIsSpace) {
        if (s.indexOf('%') < 0 && (!plusIsSpace || s.indexOf('+') < 0)) return s;
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= s.length() || !HexFormat.isHexDigit(s.charAt(i + 1)) || !HexFormat.isHexDigit(s.charAt(i + 2))) {
                    throw new BadRequest("invalid percent-encoding");
                }
                out.write(HexFormat.fromHexDigits(s, i + 1, i + 3));
                i += 2;
            } else if (c >= 0x80) {   // only in a form: not every client escapes everything
                String whole = Character.toString(s.codePointAt(i));
                out.writeBytes(whole.getBytes(StandardCharsets.UTF_8));
                i += whole.length() - 1;
            } else {
                out.write(plusIsSpace && c == '+' ? ' ' : c);
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(out.toByteArray())).toString();
        } catch (CharacterCodingException e) {
            throw new BadRequest("the URL is not UTF-8");
        }
    }

    /** The fields of an {@code application/x-www-form-urlencoded} body. */
    static Map<String, List<String>> form(byte[] body, int mostNames) {
        try {
            return pairs(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString(), mostNames);
        } catch (CharacterCodingException e) {
            throw new BadRequest("form text is not UTF-8");
        }
    }

    /** Its length is limited by that of the request line. */
    static Map<String, List<String>> query(String raw) { return pairs(raw, Integer.MAX_VALUE); }

    /** Counts while it reads: "a&a&a" takes thirty times its size once it is in a map. */
    private static Map<String, List<String>> pairs(String raw, int mostNames) {
        Map<String, List<String>> out = new HashMap<>();
        if (raw == null) return out;
        int count = 0;
        for (int at = 0, end; at < raw.length(); at = end + 1) {
            end = raw.indexOf('&', at);
            if (end < 0) end = raw.length();
            if (end == at) continue;
            String pair = raw.substring(at, end);
            if (++count > MAX_PAIRS || out.size() > mostNames) throw new BadRequest("too many form fields");
            int eq = pair.indexOf('=');
            String name = decode(eq < 0 ? pair : pair.substring(0, eq), true);
            out.computeIfAbsent(name, k -> new ArrayList<>(1)).add(eq < 0 ? "" : decode(pair.substring(eq + 1), true));
        }
        if (out.size() > mostNames) throw new BadRequest("too many form fields");
        return out;
    }
}
