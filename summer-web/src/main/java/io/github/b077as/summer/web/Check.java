package io.github.b077as.summer.web;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/** What the generated validators report to. */
public final class Check {
    private static final int MOST = 100;
    private static final Map<String, java.util.regex.Pattern> PATTERNS = new ConcurrentHashMap<>();

    private final List<Invalid.Violation> found = new ArrayList<>();
    /** For each field that failed, its first failure in a form that can be translated: a code, then the limit. */
    final Map<String, String[]> codes = new java.util.HashMap<>();

    Check() { }

    private void fail(String field, String message, String... code) {
        if (found.size() >= MOST) return;
        String name = field.isEmpty() ? "body" : field;
        found.add(new Invalid.Violation(name, message));
        codes.putIfAbsent(name, code);
    }

    List<Invalid.Violation> found() { return found; }

    void invalid(String field) { fail(field, "invalid value", "invalid"); }

    /** False, and recorded, if there is nothing to look further into. */
    public boolean required(String field, Object value) {
        if (value != null) return true;
        fail(field, "required", "required");
        return false;
    }

    public boolean length(String field, CharSequence value, int min, int max) {
        return size(field, Character.codePointCount(value, 0, value.length()), min, max, "characters");
    }

    public boolean length(String field, Collection<?> value, int min, int max) {
        return size(field, value.size(), min, max, "elements");
    }

    /** Of an array, which has no type in common with others but {@code Object}. */
    public boolean length(String field, int elements, int min, int max) {
        return size(field, elements, min, max, "elements");
    }

    private boolean size(String field, int size, int min, int max, String unit) {
        if (size < min) fail(field, "at least " + min + " " + unit, "min-" + unit, String.valueOf(min));
        else if (size > max) fail(field, "at most " + max + " " + unit, "max-" + unit, String.valueOf(max));
        else return true;
        return false;
    }

    public void range(String field, Number value, long min, long max) {
        BigDecimal number;
        try {
            number = new BigDecimal(value.toString());
        } catch (NumberFormatException e) {   // NaN and infinities
            fail(field, "not a number", "number");
            return;
        }
        if (number.compareTo(BigDecimal.valueOf(min)) < 0) fail(field, "at least " + min, "min", String.valueOf(min));
        else if (number.compareTo(BigDecimal.valueOf(max)) > 0) fail(field, "at most " + max, "max", String.valueOf(max));
    }

    public void pattern(String field, CharSequence value, String regex) {
        if (!PATTERNS.computeIfAbsent(regex, java.util.regex.Pattern::compile).matcher(value).matches()) fail(field, "has the wrong format", "format");
    }

    public void email(String field, CharSequence value) {
        String text = value.toString();
        int at = text.indexOf('@');
        int dot = text.lastIndexOf('.');
        if (text.length() > 254 || at <= 0 || at != text.lastIndexOf('@') || dot < at + 2 || dot == text.length() - 1
                || text.chars().anyMatch(c -> c <= 0x20 || c == 0x7f)) {
            fail(field, "not an e-mail address", "email");
        }
    }

    /** Runs the constraints of a value and throws {@link Invalid} with everything that failed. */
    public static <T> T valid(T value, BiConsumer<T, Check> constraints) {
        Check check = new Check();
        constraints.accept(value, check);
        check.done();
        return value;
    }

    private void done() {
        if (!found.isEmpty()) throw new Invalid(found);
    }
}
