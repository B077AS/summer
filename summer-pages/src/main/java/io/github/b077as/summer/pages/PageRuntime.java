package io.github.b077as.summer.pages;

import io.github.b077as.summer.core.Page;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.text.NumberFormat;
import java.text.DecimalFormat;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.time.temporal.TemporalAccessor;
import java.time.temporal.TemporalAmount;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

/** For generated code: what expressions mean. Nothing here fails on a missing value. */
public final class PageRuntime {
    private PageRuntime() { }

    public static <T, R> R get(T target, Function<? super T, ? extends R> member) { return target == null ? null : member.apply(target); }

    public static <T> T opt(Optional<T> value) { return value == null ? null : value.orElse(null); }

    public static Object opt(Object value) { return value instanceof Optional<?> o ? o.orElse(null) : value; }

    public static boolean none(Object value) { return opt(value) == null; }

    /** What structured data may hold: null for a missing value, empty text and a number that JSON cannot write. */
    public static Object given(Object value) {
        Object v = opt(value);
        return v instanceof CharSequence s && s.isEmpty() || v instanceof Number n && endless(n) ? null : v;
    }

    /** All parts as one text, or null when one of them is missing. */
    public static String whole(Object... parts) {
        StringBuilder out = new StringBuilder();
        for (Object part : parts) {
            if (given(part) == null) return null;
            out.append(str(part));
        }
        return out.toString();
    }

    /** Missing, false, empty text and empty lists are "no"; everything else is "yes". */
    public static boolean truthy(Object value) {
        return switch (opt(value)) {
            case null -> false;
            case Boolean b -> b;
            case CharSequence s -> !s.isEmpty();
            case Collection<?> c -> !c.isEmpty();
            case Map<?, ?> m -> !m.isEmpty();
            case Page<?> p -> !p.items().isEmpty();
            case Object[] a -> a.length > 0;
            default -> true;
        };
    }

    public static <T> T or(T first, Supplier<? extends T> fallback) { return truthy(first) ? first : fallback.get(); }

    public static boolean eq(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y) {
            if (endless(x) || endless(y)) return x.doubleValue() == y.doubleValue();
            return decimal(x).compareTo(decimal(y)) == 0;
        }
        return Objects.equals(a, b);
    }

    /** Infinity or NaN, as from {@code sum / 0.0}: no digits to compare or to add. */
    private static boolean endless(Number n) { return (n instanceof Double || n instanceof Float) && !Double.isFinite(n.doubleValue()); }

    private static BigDecimal decimal(Number n) {
        return switch (n) {
            case BigDecimal d -> d;
            case BigInteger i -> new BigDecimal(i);
            case Long l -> BigDecimal.valueOf(l);
            case Integer i -> BigDecimal.valueOf(i);
            case Short s -> BigDecimal.valueOf(s);
            case Byte b -> BigDecimal.valueOf(b);
            default -> BigDecimal.valueOf(n.doubleValue());
        };
    }

    /** Null when either side is missing, so that every comparison with it is false. */
    @SuppressWarnings("unchecked")
    private static Integer compare(Object a, Object b) {
        if (a == null || b == null) return null;
        if (a instanceof Number x && b instanceof Number y) {
            if (!endless(x) && !endless(y)) return decimal(x).compareTo(decimal(y));
            double p = x.doubleValue(), q = y.doubleValue();
            return Double.isNaN(p) || Double.isNaN(q) ? null : (Integer) Double.compare(p, q);
        }
        return ((Comparable<Object>) a).compareTo(b);
    }

    public static boolean lt(Object a, Object b) { Integer c = compare(a, b); return c != null && c < 0; }
    public static boolean le(Object a, Object b) { Integer c = compare(a, b); return c != null && c <= 0; }
    public static boolean gt(Object a, Object b) { Integer c = compare(a, b); return c != null && c > 0; }
    public static boolean ge(Object a, Object b) { Integer c = compare(a, b); return c != null && c >= 0; }

    public static Long longs(char op, Number a, Number b) {
        if (a == null || b == null || (b.longValue() == 0 && (op == '/' || op == '%'))) return null;
        long x = a.longValue(), y = b.longValue();
        return switch (op) { case '+' -> x + y; case '-' -> x - y; case '*' -> x * y; case '/' -> x / y; default -> x % y; };
    }

    public static Double doubles(char op, Number a, Number b) {
        if (a == null || b == null) return null;
        double x = a.doubleValue(), y = b.doubleValue();
        return switch (op) { case '+' -> x + y; case '-' -> x - y; case '*' -> x * y; case '/' -> x / y; default -> x % y; };
    }

    /** So large, or so small, that writing out its digits, or adding one to it, could take all memory: 1e999999999. */
    static boolean vast(Number n) { return n instanceof BigDecimal d && Math.abs((long) d.scale()) > 1000; }

    public static BigDecimal decimals(char op, Number a, Number b) {
        if (a == null || b == null || endless(a) || endless(b)) return null;
        BigDecimal x = decimal(a), y = decimal(b);
        if (vast(x) || vast(y)) return null;
        if (y.signum() == 0 && (op == '/' || op == '%')) return null;
        return switch (op) {
            case '+' -> x.add(y);
            case '-' -> x.subtract(y);
            case '*' -> x.multiply(y);
            case '/' -> x.divide(y, java.math.MathContext.DECIMAL64);
            default -> x.remainder(y);
        };
    }

    /**
     * A single value as text. A whole object is refused, which the compiler does already where it can tell: its
     * {@code toString} may hold what no page should.
     */
    public static String str(Object value) {
        return switch (opt(value)) {
            case null -> "";
            case Enum<?> e -> e.name();
            case BigDecimal d -> vast(d) ? d.toString() : d.toPlainString();
            case CharSequence s -> s.toString();
            case Number n -> n.toString();
            case Boolean b -> b.toString();
            case Character c -> c.toString();
            case TemporalAccessor t -> t.toString();
            case TemporalAmount t -> t.toString();
            case ZoneId z -> z.toString();
            case Date d -> d.toString();
            case UUID u -> u.toString();
            case URI u -> u.toString();
            case Locale l -> l.toLanguageTag();
            case Object o -> throw new IllegalArgumentException("cannot print a " + o.getClass().getSimpleName() + ": print one of its fields");
        };
    }

    public static <T> Iterable<T> each(Iterable<T> items) { return items == null ? List.of() : items; }

    public static <T> Iterable<T> each(Page<T> page) { return page == null ? List.of() : page.items(); }

    public static <T> Iterable<T> each(T[] items) { return items == null ? List.of() : Arrays.asList(items); }

    public static <T> Iterable<T> each(Optional<? extends Iterable<T>> items) { return items == null || items.isEmpty() ? List.of() : each(items.get()); }

    public static String upper(PageHtml html, Object value) { return none(value) ? null : str(value).toUpperCase(html.locale); }

    public static String lower(PageHtml html, Object value) { return none(value) ? null : str(value).toLowerCase(html.locale); }

    public static String number(PageHtml html, Object value, String pattern) {
        if (!(opt(value) instanceof Number n)) return null;
        if (vast(n)) return n.toString();
        NumberFormat format = NumberFormat.getNumberInstance(html.locale);
        if (pattern != null && format instanceof DecimalFormat decimal) decimal.applyPattern(pattern);
        return format.format(n);
    }

    public static String date(PageHtml html, Object value, String pattern) { return time(html, value, pattern, 0); }

    public static String time(PageHtml html, Object value, String pattern) { return time(html, value, pattern, 1); }

    public static String datetime(PageHtml html, Object value, String pattern) { return time(html, value, pattern, 2); }

    /** A moment is shown in the application's zone; a local value is shown as it is. */
    private static TemporalAccessor local(PageHtml html, Object value) {
        return switch (value) {
            case Instant i -> i.atZone(html.zone);
            case OffsetDateTime o -> o.atZoneSameInstant(html.zone);
            case ZonedDateTime z -> z.withZoneSameInstant(html.zone);
            case Date d -> Instant.ofEpochMilli(d.getTime()).atZone(html.zone);
            case LocalDate d -> d;
            case LocalDateTime d -> d;
            case LocalTime t -> t;
            default -> throw new IllegalArgumentException("not a date or time: " + value.getClass().getSimpleName());
        };
    }

    private static String time(PageHtml html, Object value, String pattern, int kind) {
        Object v = opt(value);
        if (v == null) return null;
        DateTimeFormatter format = pattern != null ? DateTimeFormatter.ofPattern(pattern)
                : kind == 0 ? DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
                : kind == 1 ? DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT)
                : DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT);
        return format.withLocale(html.locale).format(local(html, v));
    }

    /**
     * "3 minutes ago", "in 2 days". Other languages give the messages {@code ago.now}, {@code ago.past} ("{0} ago"),
     * {@code ago.future}, and {@code ago.minute}, {@code ago.minutes} ("{0} minutes") and so on.
     */
    public static String ago(PageHtml html, Object value) {
        Object v = opt(value);
        if (v == null) return null;
        Instant then = switch (v) {
            case Instant i -> i;
            case OffsetDateTime o -> o.toInstant();
            case ZonedDateTime z -> z.toInstant();
            case Date d -> Instant.ofEpochMilli(d.getTime());
            case LocalDateTime d -> d.atZone(html.zone).toInstant();
            case LocalDate d -> d.atStartOfDay(html.zone).toInstant();
            default -> throw new IllegalArgumentException("not a moment: " + v.getClass().getSimpleName());
        };
        long seconds = Duration.between(then, Instant.now()).toSeconds();
        long size = Math.abs(seconds);
        if (size < 45) return Objects.requireNonNullElse(html.optional("ago.now"), "just now");
        long amount;
        String unit;
        if (size < 3600) { amount = Math.max(1, size / 60); unit = "minute"; }
        else if (size < 86_400) { amount = size / 3600; unit = "hour"; }
        else if (size < 30 * 86_400L) { amount = size / 86_400; unit = "day"; }
        else if (size < 365 * 86_400L) { amount = size / (30 * 86_400L); unit = "month"; }
        else { amount = size / (365 * 86_400L); unit = "year"; }
        String plural = unit + (amount == 1 ? "" : "s");
        String words = Objects.requireNonNullElse(html.optional("ago." + plural, amount), amount + " " + plural);
        String sentence = html.optional(seconds > 0 ? "ago.past" : "ago.future", words);
        return sentence != null ? sentence : seconds > 0 ? words + " ago" : "in " + words;
    }
}
