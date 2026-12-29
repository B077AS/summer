package io.github.b077as.summer.redis;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** Commands as bytes. Each argument goes with its length before it, so that no value can become a command. */
final class Command {
    /** These change or occupy the connection that everybody shares. */
    private static final Set<String> NOT_SHARED = Set.of("SUBSCRIBE", "PSUBSCRIBE", "SSUBSCRIBE", "UNSUBSCRIBE", "PUNSUBSCRIBE", "SUNSUBSCRIBE", "MONITOR",
            "MULTI", "EXEC", "DISCARD", "WATCH", "UNWATCH", "SELECT", "HELLO", "AUTH", "RESET", "QUIT", "SYNC", "PSYNC", "READONLY", "READWRITE", "ASKING",
            "BLPOP", "BRPOP", "BRPOPLPUSH", "BLMOVE", "BLMOVEM", "BLMPOP", "BZPOPMIN", "BZPOPMAX", "BZMPOP", "BZMOVE", "WAIT", "WAITAOF", "REPLCONF");

    private byte[] bytes;
    private int size;
    private final int longest;

    private Command(int longest, int first) {
        this.longest = longest;
        this.bytes = new byte[first];
    }

    /** @param longest how many bytes one argument may have */
    static byte[] encode(int longest, Object... arguments) {
        Command out = new Command(longest, 64);
        out.add(arguments);
        return out.done();
    }

    /** Several at once, one after the other. */
    static byte[] encode(int longest, Iterable<Object[]> commands) {
        Command out = new Command(longest, 256);
        for (Object[] each : commands) out.add(each);
        return out.done();
    }

    private byte[] done() { return size == bytes.length ? bytes : Arrays.copyOf(bytes, size); }

    private void add(Object[] arguments) {
        if (arguments.length == 0) throw new IllegalArgumentException("a command has a name");
        header('*', arguments.length);
        for (Object argument : arguments) argument(argument);
    }

    /** For {@code redis.run}: refuses what would take the connection away from everybody else. */
    static void shared(Object... command) {
        if (command.length == 0) throw new IllegalArgumentException("a command has a name");
        String name = word(command[0]).toUpperCase(Locale.ROOT);
        String why = null;
        if (NOT_SHARED.contains(name)) {
            why = name.equals("MULTI") || name.equals("EXEC") ? ": use redis.atomic(...)" : "";
        } else if (command.length > 1 && name.equals("CLIENT")) {
            String what = word(command[1]).toUpperCase(Locale.ROOT);
            if (Set.of("REPLY", "TRACKING", "CACHING", "SETNAME", "NO-EVICT", "NO-TOUCH", "PAUSE").contains(what)) why = "";
        } else if (command.length > 1 && name.equals("SCRIPT") && "DEBUG".equalsIgnoreCase(word(command[1]))) {
            why = "";
        } else if (name.startsWith("XREAD") || name.equals("TS.READ")) {
            // in XREADGROUP the names of the group and of the consumer come first, and they can be any word
            for (int i = name.equals("XREADGROUP") ? 4 : 1; i < command.length; i++) {
                String text = word(command[i]);
                if (text.equalsIgnoreCase("STREAMS")) break;        // names of keys from here on
                if (text.equalsIgnoreCase("BLOCK")) why = " with BLOCK";
            }
        }
        if (why != null) throw new IllegalArgumentException(name + (why.startsWith(":") ? "" : why) + " would stop everybody else on the shared connection"
                + (why.startsWith(":") ? why : ""));
    }

    /** An argument as a word of a command: also one that is given as bytes. */
    static String word(Object argument) { return argument instanceof byte[] raw ? new String(raw, StandardCharsets.UTF_8) : String.valueOf(argument); }

    private void argument(Object value) {
        switch (value) {
            case null -> throw new IllegalArgumentException("null is not a value for Redis");
            case byte[] raw -> raw(raw, raw.length);
            case String text -> text(text);
            case Integer _, Long _, Short _, Byte _ -> text(value.toString());
            case Double d -> text(number(d));
            case Float f -> text(number(f.doubleValue()));
            case Number _, UUID _, Character _ -> text(value.toString());
            case Enum<?> e -> text(e.name());
            default -> throw new IllegalArgumentException("a value for Redis is a text, a number or bytes, not a " + value.getClass().getName());
        }
    }

    private static String number(double value) {
        if (Double.isNaN(value)) throw new IllegalArgumentException("NaN is not a value for Redis");
        if (Double.isInfinite(value)) return value > 0 ? "+inf" : "-inf";
        return value == Math.rint(value) && Math.abs(value) < 1e15 ? Long.toString((long) value) : Double.toString(value);
    }

    private void text(String text) {
        int length = text.length();
        room(length + 16);
        int start = size;
        header('$', length);
        int at = size;
        for (int i = 0; i < length; i++) {
            char c = text.charAt(i);
            if (c >= 0x80) {
                size = start;
                ByteBuffer utf8 = utf8(text);
                raw(utf8.array(), utf8.limit());
                return;
            }
            bytes[at++] = (byte) c;
        }
        limit(length);
        size = at;
        end();
    }

    /** One argument as it goes to Redis: of a key, this says which server of a Cluster has it. */
    static byte[] bytes(Object value) {
        return switch (value) {
            case byte[] raw -> raw;
            case Double d -> number(d).getBytes(StandardCharsets.US_ASCII);
            case Float f -> number(f.doubleValue()).getBytes(StandardCharsets.US_ASCII);
            case Enum<?> e -> e.name().getBytes(StandardCharsets.UTF_8);
            case String text -> Arrays.copyOf(utf8(text).array(), utf8(text).limit());
            default -> value.toString().getBytes(StandardCharsets.UTF_8);
        };
    }

    /** Half a character is refused: as a question mark, two different keys would be one. */
    static ByteBuffer utf8(String text) {
        try {
            return StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text));
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("not a text: it has half of a character in it");
        }
    }

    private void raw(byte[] value, int length) {
        limit(length);
        room(length + 16);
        header('$', length);
        System.arraycopy(value, 0, bytes, size, length);
        size += length;
        end();
    }

    private void limit(int length) {
        if (length > longest) {
            throw new IllegalArgumentException("a value of " + length + " bytes: redis.max-value allows " + longest
                    + ". Large values hold up everybody on the shared connection");
        }
    }

    private void header(char type, int number) {
        room(16);
        bytes[size++] = (byte) type;
        String digits = Integer.toString(number);
        for (int i = 0; i < digits.length(); i++) bytes[size++] = (byte) digits.charAt(i);
        end();
    }

    private void end() {
        room(2);
        bytes[size++] = '\r';
        bytes[size++] = '\n';
    }

    private void room(int more) {
        if (size + more > bytes.length) bytes = Arrays.copyOf(bytes, Math.max(bytes.length * 2, size + more + 16));
    }
}
