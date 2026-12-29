package io.github.b077as.summer.redis;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads what a server answers (RESP3). Whatever the server sends, it takes bounded memory: an answer that is too large is read to
 * its end and thrown away, and one that is no answer at all ends the connection.
 */
final class Answers {
    /** An error the server answered with. */
    record Refused(String text) { }

    /** Something it sent without being asked. */
    record Push(List<Object> content) { }

    /** For all the parts of one answer together. */
    static final int LARGEST = 64 * 1024 * 1024;
    private static final int DEEPEST = 32;
    private static final int LONGEST_LINE = 64 * 1024;
    /** What an element costs besides its content. */
    private static final int EACH = 48;

    private final InputStream in;
    private final int longest;
    private final byte[] buffer = new byte[1 << 16];
    private int at;
    private int end;
    private long spent;
    private String over;
    /** When something last came, in nanoseconds. */
    volatile long heard = System.nanoTime();

    Answers(InputStream in, int longest) {
        this.in = in;
        this.longest = longest;
    }

    /** The next one: null, a {@code byte[]}, String, Long, Double, Boolean, List, Map, {@link Refused} or {@link Push}. */
    Object next() throws IOException {
        spent = 0;
        over = null;
        Object answer = value(read(), 0);
        if (over == null) return answer;
        // taken for the answer to a command, every answer after it would go to the wrong one
        if (answer instanceof Push) throw new IOException("a message from the server that is too large: " + over);
        return new Refused(over);
    }

    private Object value(int type, int depth) throws IOException {
        if (depth > DEEPEST) throw new IOException("an answer inside more than " + DEEPEST + " others");
        spend(EACH);
        return switch (type) {
            case '+', '(' -> line();
            case '-' -> new Refused(line());
            case ':' -> number();
            case '_' -> {
                line();
                yield null;
            }
            case '#' -> switch (line()) {
                case "t" -> true;
                case "f" -> false;
                default -> throw new IOException("neither true nor false");
            };
            case ',' -> decimal(line());
            case '$' -> bulk();
            case '=' -> {
                byte[] text = bulk();       // txt: or mkd: before it
                yield text == null || text.length < 4 ? text : java.util.Arrays.copyOfRange(text, 4, text.length);
            }
            case '!' -> {
                byte[] text = bulk();
                yield new Refused(text == null ? "" : new String(text, StandardCharsets.UTF_8));
            }
            case '*', '~' -> list(depth);
            case '>' -> {
                if (depth > 0) throw new IOException("a message inside an answer");
                List<Object> content = list(depth);
                yield new Push(content == null ? List.of() : content);
            }
            case '%' -> map(depth);
            case '|' -> {       // something about the answer, which comes next
                map(depth);
                yield value(read(), depth + 1);
            }
            default -> throw new IOException("not an answer of Redis (it begins with byte " + type + "). Is there another server, or TLS, at this address?");
        };
    }

    private void spend(long bytes) {
        spent += bytes;
        if (over == null && spent > LARGEST) over = "TOOLARGE the answer has more than " + LARGEST / 1024 / 1024 + " MB: ask for less at once";
    }

    private List<Object> list(int depth) throws IOException {
        int n = count();
        if (n < 0) return null;
        List<Object> out = new ArrayList<>(Math.min(n, 1024));
        for (int i = 0; i < n; i++) {
            Object value = value(read(), depth + 1);
            if (over == null) out.add(value);
            else out = new ArrayList<>(0);      // the rest is only read
        }
        return out;
    }

    private Map<Object, Object> map(int depth) throws IOException {
        int n = count();
        Map<Object, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            Object key = value(read(), depth + 1);
            Object value = value(read(), depth + 1);
            if (over == null) out.put(key instanceof byte[] text ? new String(text, StandardCharsets.UTF_8) : key, value);
            else out = new LinkedHashMap<>();
        }
        return out;
    }

    private int count() throws IOException {
        long n = number();
        if (n < -1 || n > 100_000_000) throw new IOException("a list of " + n);
        return (int) n;
    }

    private byte[] bulk() throws IOException {
        long n = number();
        if (n < -1 || n > Integer.MAX_VALUE) throw new IOException("a text of " + n + " bytes");
        if (n == -1) return null;
        if (n > longest && over == null) over = "TOOLARGE a value of " + n + " bytes: redis.max-value allows " + longest;
        spend(n);
        byte[] out = null;
        if (over != null) {
            skip(n);
        } else {
            out = new byte[(int) n];
            for (int done = 0; done < n; ) {
                if (at == end) fill();
                int some = Math.min((int) n - done, end - at);
                System.arraycopy(buffer, at, out, done, some);
                at += some;
                done += some;
            }
        }
        if (read() != '\r' || read() != '\n') throw new IOException("a text without its end");
        return out;
    }

    private void skip(long n) throws IOException {
        while (n > 0) {
            if (at == end) fill();
            int some = (int) Math.min(n, end - at);
            at += some;
            n -= some;
        }
    }

    private long number() throws IOException {
        long n = 0;
        int digits = 0;
        int c = read();
        boolean negative = c == '-';
        if (c == '-' || c == '+') c = read();
        for (; c != '\r'; c = read()) {
            if (c < '0' || c > '9' || ++digits > 19) throw new IOException("not a number");
            n = n * 10 + c - '0';       // Long.MIN_VALUE comes out right too
        }
        if (digits == 0 || n < 0 && !(negative && n == Long.MIN_VALUE) || read() != '\n') throw new IOException("not a number");
        return negative ? -n : n;
    }

    private static double decimal(String text) throws IOException {
        try {
            return switch (text) {
                case "inf" -> Double.POSITIVE_INFINITY;
                case "-inf" -> Double.NEGATIVE_INFINITY;
                case "nan", "-nan" -> Double.NaN;
                default -> Double.parseDouble(text);
            };
        } catch (NumberFormatException e) {
            throw new IOException("not a number");
        }
    }

    private String line() throws IOException {
        byte[] text = new byte[32];
        int n = 0;
        for (int c = read(); c != '\r'; c = read()) {
            if (n == LONGEST_LINE) throw new IOException("a line without an end");
            if (n == text.length) text = java.util.Arrays.copyOf(text, n * 2);
            text[n++] = (byte) c;
        }
        if (read() != '\n') throw new IOException("a line without its end");
        spend(n);
        return new String(text, 0, n, StandardCharsets.UTF_8);
    }

    private int read() throws IOException {
        if (at == end) fill();
        return buffer[at++] & 0xff;
    }

    private void fill() throws IOException {
        int n = in.read(buffer);
        if (n <= 0) throw new EOFException("the server closed the connection");
        heard = System.nanoTime();
        at = 0;
        end = n;
    }

    /** With texts instead of bytes. */
    static Object text(Object answer) {
        return switch (answer) {
            case null -> null;
            case Refused refused -> throw error(refused);
            case byte[] raw -> new String(raw, StandardCharsets.UTF_8);
            case List<?> list -> {
                List<Object> out = new ArrayList<>(list.size());
                for (Object each : list) out.add(text(each));
                yield out;
            }
            case Map<?, ?> map -> {
                Map<Object, Object> out = new LinkedHashMap<>();
                map.forEach((key, value) -> out.put(key, text(value)));
                yield out;
            }
            default -> answer;
        };
    }

    /** What an error says, without the arguments that some of them repeat. */
    static RedisException error(Refused refused) {
        String text = refused.text();
        int arguments = text.indexOf(", with args beginning with");
        if (arguments > 0) text = text.substring(0, arguments);
        if (text.length() > 300) text = text.substring(0, 300) + "...";
        return new RedisException("Redis refused: " + text.replaceAll("\\p{Cntrl}", " "));
    }
}
