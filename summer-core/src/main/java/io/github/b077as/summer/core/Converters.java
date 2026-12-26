package io.github.b077as.summer.core;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The types a configuration value can have. */
public final class Converters {
    private static final Pattern DURATION_TEXT = Pattern.compile("(\\d{1,18})(ns|us|ms|s|m|h|d)");

    private static final Pattern SIZE_TEXT = Pattern.compile("(\\d{1,18}) ?([KMGT]?B)?", Pattern.CASE_INSENSITIVE);

    private static final int MAX_DIGITS = 1000;

    private Converters() { }

    /** Reading a number takes a time that grows with the square of its length. */
    private static String digits(String s) {
        String t = s.strip();
        if (t.length() > MAX_DIGITS) throw new IllegalArgumentException();
        return t;
    }

    public static final Converter<String> STRING = new Converter<>("text", s -> s);
    public static final Converter<Integer> INT = new Converter<>("a whole number", s -> Integer.valueOf(s.strip()));
    public static final Converter<Long> LONG = new Converter<>("a whole number", s -> Long.valueOf(s.strip()));
    public static final Converter<Short> SHORT = new Converter<>("a small whole number", s -> Short.valueOf(s.strip()));
    public static final Converter<Byte> BYTE = new Converter<>("a number from -128 to 127", s -> Byte.valueOf(s.strip()));
    public static final Converter<Double> DOUBLE = new Converter<>("a number", s -> Double.valueOf(s.strip()));
    public static final Converter<Float> FLOAT = new Converter<>("a number", s -> Float.valueOf(s.strip()));
    public static final Converter<BigDecimal> BIG_DECIMAL = new Converter<>("a number", s -> {
        BigDecimal number = new BigDecimal(digits(s));
        // 1e999999999 is short to write, and a gigabyte once it is printed or added to 1
        if (Math.abs((long) number.scale()) > MAX_DIGITS) throw new IllegalArgumentException();
        return number;
    });
    public static final Converter<BigInteger> BIG_INTEGER = new Converter<>("a whole number", s -> new BigInteger(digits(s)));
    public static final Converter<Boolean> BOOLEAN = new Converter<>("true or false", s -> switch (s.strip().toLowerCase(Locale.ROOT)) {
        case "true" -> true;
        case "false" -> false;
        default -> throw new IllegalArgumentException();
    });
    public static final Converter<Duration> DURATION = new Converter<>("a duration such as 500ms, 30s, 5m, 2h, 1d or PT30S", s -> {
        String t = s.strip();
        Matcher m = DURATION_TEXT.matcher(t);
        if (!m.matches()) return Duration.parse(t);
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2)) {
            case "ns" -> Duration.ofNanos(n);
            case "us" -> Duration.ofNanos(Math.multiplyExact(n, 1000L));
            case "ms" -> Duration.ofMillis(n);
            case "s" -> Duration.ofSeconds(n);
            case "m" -> Duration.ofMinutes(n);
            case "h" -> Duration.ofHours(n);
            default -> Duration.ofDays(n);
        };
    });
    /** In bytes; 1 KB is 1024 of them. */
    public static final Converter<Long> SIZE = new Converter<>("a size such as 500KB, 20MB or 2GB", s -> {
        Matcher m = SIZE_TEXT.matcher(s.strip());
        if (!m.matches()) throw new IllegalArgumentException();
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2) == null ? "" : m.group(2).toUpperCase(Locale.ROOT)) {
            case "KB" -> Math.multiplyExact(n, 1L << 10);
            case "MB" -> Math.multiplyExact(n, 1L << 20);
            case "GB" -> Math.multiplyExact(n, 1L << 30);
            case "TB" -> Math.multiplyExact(n, 1L << 40);
            default -> n;
        };
    });
    public static final Converter<Path> PATH = new Converter<>("a file path", s -> Path.of(s.strip()));
    public static final Converter<URI> URI_VALUE = new Converter<>("a URI", s -> URI.create(s.strip()));
    public static final Converter<java.util.UUID> UUID_VALUE = new Converter<>("a UUID", s -> java.util.UUID.fromString(s.strip()));

    /** Enum constants match ignoring case, with {@code -} standing for {@code _}. */
    public static <E extends Enum<E>> Converter<E> enumOf(E[] values) {
        StringBuilder expected = new StringBuilder("one of");
        for (E v : values) expected.append(' ').append(v.name());
        return new Converter<>(expected.toString(), s -> {
            String wanted = s.strip().replace('-', '_');
            for (E v : values) if (v.name().equalsIgnoreCase(wanted)) return v;
            throw new IllegalArgumentException();
        });
    }
}
