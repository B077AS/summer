package io.github.b077as.summer.web;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** RFC 7578, strictly: what a browser sends is accepted, anything ambiguous is a 400. */
final class Multipart {
    private static final int MAX_PART_HEADERS = 4096;
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] BLANK_LINE = {'\r', '\n', '\r', '\n'};

    private Multipart() { }

    static Form parse(String contentType, byte[] body, int maxParts) {
        String boundary = parameters(contentType).get("boundary");
        if (boundary == null || boundary.isEmpty() || boundary.length() > 70 || boundary.endsWith(" ")
                || !boundary.chars().allMatch(c -> Character.isLetterOrDigit(c) && c < 0x80 || "'()+_,-./:=? ".indexOf(c) >= 0)) {
            throw new BadRequest("a multipart body needs a valid boundary");
        }
        byte[] first = ("--" + boundary).getBytes(StandardCharsets.US_ASCII);
        byte[] delimiter = ("\r\n--" + boundary).getBytes(StandardCharsets.US_ASCII);
        if (!startsWith(body, 0, first)) throw malformed();

        Map<String, List<String>> fields = new HashMap<>();
        Map<String, List<Upload>> files = new HashMap<>();
        int at = first.length;
        for (int parts = 0; ; parts++) {
            if (startsWith(body, at, new byte[] {'-', '-'})) {
                int rest = body.length - at - 2;
                if (rest != 0 && !(rest == 2 && startsWith(body, at + 2, CRLF))) throw malformed();
                return new Form(fields, files);
            }
            if (parts == maxParts) throw new BadRequest("too many form parts");
            if (!startsWith(body, at, CRLF)) throw malformed();
            at += 2;
            int headersEnd = find(body, at, Math.min(body.length, at + MAX_PART_HEADERS), BLANK_LINE);
            if (headersEnd < 0) throw malformed();
            String disposition = null;
            String type = "application/octet-stream";
            for (String line : utf8(body, at, headersEnd).split("\r\n")) {
                int colon = line.indexOf(':');
                if (colon <= 0) throw malformed();
                String header = line.substring(0, colon).toLowerCase(Locale.ROOT);
                String value = line.substring(colon + 1).strip();
                if (header.equals("content-disposition")) {
                    if (disposition != null) throw malformed();
                    disposition = value;
                } else if (header.equals("content-type")) {
                    type = value;
                }
            }
            int start = headersEnd + BLANK_LINE.length;
            int end = find(body, start, body.length, delimiter);
            if (end < 0 || disposition == null || !disposition.regionMatches(true, 0, "form-data", 0, 9)) throw malformed();
            Map<String, String> parameters = parameters(disposition);
            String name = parameters.get("name");
            if (name == null) throw malformed();
            String filename = parameters.get("filename");
            if (filename == null) {
                fields.computeIfAbsent(name, k -> new ArrayList<>(1)).add(utf8(body, start, end));
            } else if (!filename.isEmpty() || end > start) {   // an empty file input sends an empty part
                String base = filename.substring(Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\')) + 1);
                files.computeIfAbsent(name, k -> new ArrayList<>(1)).add(new Upload(name, base, type, Arrays.copyOfRange(body, start, end)));
            }
            at = end + delimiter.length;
        }
    }

    /** The {@code ; key=value} or {@code ; key="value"} parameters of a header value. */
    static Map<String, String> parameters(String header) {
        Map<String, String> out = new HashMap<>();
        int at = header.indexOf(';');
        while (at >= 0 && at < header.length()) {
            int eq = header.indexOf('=', at + 1);
            if (eq < 0) break;
            String key = header.substring(at + 1, eq).strip().toLowerCase(Locale.ROOT);
            String value;
            int next;
            if (eq + 1 < header.length() && header.charAt(eq + 1) == '"') {
                int close = header.indexOf('"', eq + 2);   // browsers send a quote inside a name as %22
                if (close < 0) throw malformed();
                value = header.substring(eq + 2, close);
                next = header.indexOf(';', close + 1);
                String between = header.substring(close + 1, next < 0 ? header.length() : next);
                if (!between.isBlank()) throw malformed();
            } else {
                next = header.indexOf(';', eq + 1);
                value = header.substring(eq + 1, next < 0 ? header.length() : next).strip();
            }
            if (out.put(key, value) != null) throw malformed();
            at = next;
        }
        return out;
    }

    private static BadRequest malformed() { return new BadRequest("malformed multipart body"); }

    private static String utf8(byte[] bytes, int from, int to) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, from, to - from)).toString();
        } catch (CharacterCodingException e) {
            throw new BadRequest("form text is not UTF-8");
        }
    }

    private static boolean startsWith(byte[] body, int at, byte[] prefix) {
        return at + prefix.length <= body.length && Arrays.equals(body, at, at + prefix.length, prefix, 0, prefix.length);
    }

    private static int find(byte[] body, int from, int to, byte[] what) {
        for (int i = from; i + what.length <= to; i++) {
            if (body[i] == what[0] && startsWith(body, i, what)) return i;
        }
        return -1;
    }
}
