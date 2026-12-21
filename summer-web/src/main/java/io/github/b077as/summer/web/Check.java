package io.github.b077as.summer.web;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** What the generated validators report to. */
public final class Check {
    private static final int MOST = 100;
    private static final Map<String, java.util.regex.Pattern> PATTERNS = new ConcurrentHashMap<>();

    private final List<Invalid.Violation> found = new ArrayList<>();

    Check() { }

    private void fail(String field, String message) {
        if (found.size() < MOST) found.add(new Invalid.Violation(field.isEmpty() ? "body" : field, message));
    }

    /** False, and recorded, if there is nothing to look further into. */
    public boolean required(String field, Object value) {
        if (value != null) return true;
        fail(field, "required");
        return false;
    }

    public boolean length(String field, CharSequence value, int min, int max) {
        return size(field, Character.codePointCount(value, 0, value.length()), min, max, "characters");
    }

    public boolean length(String field, Collection<?> value, int min, int max) {
        return size(field, value.size(), min, max, "elements");
    }

    private boolean size(String field, int size, int min, int max, String unit) {
        if (size < min) fail(field, "at least " + min + " " + unit);
        else if (size > max) fail(field, "at most " + max + " " + unit);
        else return true;
        return false;
    }

    public void range(String field, Number value, long min, long max) {
        BigDecimal number;
        try {
            number = new BigDecimal(value.toString());
        } catch (NumberFormatException e) {   // NaN and infinities
            fail(field, "not a number");
            return;
        }
        if (number.compareTo(BigDecimal.valueOf(min)) < 0) fail(field, "at least " + min);
        else if (number.compareTo(BigDecimal.valueOf(max)) > 0) fail(field, "at most " + max);
    }

    public void pattern(String field, CharSequence value, String regex) {
        if (!PATTERNS.computeIfAbsent(regex, java.util.regex.Pattern::compile).matcher(value).matches()) fail(field, "has the wrong format");
    }

    public void email(String field, CharSequence value) {
        String text = value.toString();
        int at = text.indexOf('@');
        int dot = text.lastIndexOf('.');
        if (text.length() > 254 || at <= 0 || at != text.lastIndexOf('@') || dot < at + 2 || dot == text.length() - 1
                || text.chars().anyMatch(c -> c <= 0x20 || c == 0x7f)) {
            fail(field, "not an e-mail address");
        }
    }

    void done() {
        if (!found.isEmpty()) throw new Invalid(found);
    }
}
