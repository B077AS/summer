package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Status;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * RFC 7578, strictly: what a browser sends is accepted, anything ambiguous is a 400. One parser for a body in memory and one
 * that still arrives: it looks at a window of the body, which is all of it in the first case. In the second, files go to the
 * disk piece by piece and only the text fields are kept.
 */
final class Multipart {
    private static final int MAX_PART_HEADERS = 4096;
    /** All text fields together, of a body that is too large for the memory. */
    static final int MAX_TEXT = 1024 * 1024;
    private static final int WINDOW = 64 * 1024;
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] BLANK_LINE = {'\r', '\n', '\r', '\n'};

    private final InputStream more;      // null: the window is everything
    private final Spool spool;
    private final int maxParts;
    private final Map<String, List<String>> fields = new HashMap<>();
    private final Map<String, List<Upload>> files = new HashMap<>();
    private byte[] window;
    private int at;
    private int end;
    private int text;

    private Multipart(byte[] window, int end, InputStream more, int maxParts, Spool spool) {
        this.window = window;
        this.end = end;
        this.more = more;
        this.maxParts = maxParts;
        this.spool = spool;
    }

    static Form parse(String contentType, byte[] body, int maxParts) {
        try {
            return new Multipart(body, body.length, null, maxParts, null).parse(contentType);
        } catch (IOException e) {
            throw new IllegalStateException(e);      // nothing is read or written
        }
    }

    /** The files are the caller's to delete, also those of a form that turns out to be broken: {@link Spool.Files}. */
    static Form parse(String contentType, InputStream body, int maxParts, Spool spool) throws IOException {
        return new Multipart(new byte[WINDOW], 0, body, maxParts, spool).parse(contentType);
    }

    private Form parse(String contentType) throws IOException {
        String boundary = parameters(contentType).get("boundary");
        if (boundary == null || boundary.isEmpty() || boundary.length() > 70 || boundary.endsWith(" ")
                || !boundary.chars().allMatch(c -> Character.isLetterOrDigit(c) && c < 0x80 || "'()+_,-./:=? ".indexOf(c) >= 0)) {
            throw new BadRequest("a multipart body needs a valid boundary");
        }
        byte[] first = ("--" + boundary).getBytes(StandardCharsets.US_ASCII);
        byte[] delimiter = ("\r\n--" + boundary).getBytes(StandardCharsets.US_ASCII);
        if (!next(first)) throw malformed();
        for (int parts = 0; ; parts++) {
            if (next(new byte[] {'-', '-'})) {
                next(CRLF);
                if (has(1)) throw malformed();
                return new Form(fields, files);
            }
            if (parts == maxParts) throw new BadRequest("too many form parts");
            if (!next(CRLF)) throw malformed();
            part(delimiter);
        }
    }

    private void part(byte[] delimiter) throws IOException {
        has(MAX_PART_HEADERS);
        int headersEnd = find(window, at, Math.min(end, at + MAX_PART_HEADERS), BLANK_LINE);
        if (headersEnd < 0) throw malformed();
        String disposition = null;
        String type = "application/octet-stream";
        for (String line : utf8(window, at, headersEnd).split("\r\n")) {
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
        at = headersEnd + BLANK_LINE.length;
        if (disposition == null || !disposition.regionMatches(true, 0, "form-data", 0, 9)) throw malformed();
        Map<String, String> parameters = parameters(disposition);
        String name = parameters.get("name");
        if (name == null) throw malformed();
        String filename = parameters.get("filename");
        String base = filename == null ? null : filename.substring(Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\')) + 1);

        if (more == null) {
            int stop = find(window, at, end, delimiter);
            if (stop < 0) throw malformed();
            if (filename == null) field(name, utf8(window, at, stop));
            else if (!filename.isEmpty() || stop > at) file(new Upload(name, base, type, Arrays.copyOfRange(window, at, stop)));
            at = stop + delimiter.length;
        } else if (filename == null) {
            ByteArrayOutputStream value = new ByteArrayOutputStream();
            content(delimiter, (bytes, from, length) -> {
                text += length;
                if (text > MAX_TEXT) throw new HttpError(Status.CONTENT_TOO_LARGE, "the text fields of the form are too large");
                value.write(bytes, from, length);
            });
            field(name, utf8(value.toByteArray(), 0, value.size()));
        } else {
            Spool.File file = spool.open();
            try (file) {
                content(delimiter, file::write);
            }
            if (!filename.isEmpty() || file.size() > 0) file(new Upload(name, base, type, file));
        }
    }

    private void field(String name, String value) { fields.computeIfAbsent(name, k -> new ArrayList<>(1)).add(value); }

    /** An empty file input sends an empty part, which is none. */
    private void file(Upload file) { files.computeIfAbsent(file.name(), k -> new ArrayList<>(1)).add(file); }

    private interface Out {
        void write(byte[] bytes, int from, int length) throws IOException;
    }

    /** Everything up to the delimiter, which may lie across two windows. */
    private void content(byte[] delimiter, Out out) throws IOException {
        while (true) {
            int stop = find(window, at, end, delimiter);
            int safe = stop >= 0 ? stop : Math.max(at, end - delimiter.length + 1);
            if (safe > at) out.write(window, at, safe - at);
            at = safe;
            if (stop >= 0) {
                at += delimiter.length;
                return;
            }
            if (!read()) throw malformed();
        }
    }

    /** True if {@code expected} comes next, which is then behind us. */
    private boolean next(byte[] expected) throws IOException {
        if (!has(expected.length) || !startsWith(window, at, expected)) return false;
        at += expected.length;
        return true;
    }

    /** Whether at least {@code n} bytes are left, after reading that far. */
    private boolean has(int n) throws IOException {
        while (end - at < n) if (!read()) return false;
        return true;
    }

    private boolean read() throws IOException {
        if (more == null) return false;
        if (at > 0) {
            System.arraycopy(window, at, window, 0, end - at);
            end -= at;
            at = 0;
        }
        int n = more.read(window, end, window.length - end);
        if (n < 0) return false;
        end += n;
        return true;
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
