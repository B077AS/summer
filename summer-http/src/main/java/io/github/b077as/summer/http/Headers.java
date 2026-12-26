package io.github.b077as.summer.http;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * An ordered, case-insensitive multimap of header fields. Names are stored in lower case. Values are kept exactly as received
 * (ISO-8859-1, outer whitespace trimmed); the engine never merges or reorders fields.
 * Not thread safe: a request's headers belong to the one handler thread that serves it.
 */
public final class Headers {
    public Headers() { this(false); }

    /** @param outgoing the headers of a response: every name and value is checked, whichever way it gets in */
    Headers(boolean outgoing) { this.outgoing = outgoing; }

    private final boolean outgoing;
    private String[] names = new String[12];
    private String[] values = new String[12];
    private int size;

    public int size() { return size; }
    public String nameAt(int i) { check(i); return names[i]; }
    public String valueAt(int i) { check(i); return values[i]; }

    /** First value of the field, or null. */
    public String first(String name) {
        for (int i = 0; i < size; i++) if (names[i].equalsIgnoreCase(name)) return values[i];
        return null;
    }

    /** All values of the field in arrival order (empty if none). */
    public List<String> all(String name) {
        List<String> out = new ArrayList<>(2);
        for (int i = 0; i < size; i++) if (names[i].equalsIgnoreCase(name)) out.add(values[i]);
        return out;
    }

    public boolean contains(String name) { return first(name) != null; }

    /**
     * Appends a field. Those of a {@link Response} refuse what does not belong in a header, such as a line break; for others
     * the caller must have validated name and value.
     */
    public Headers add(String name, String value) {
        if (outgoing) Response.validate(name, value);
        return append(name, value);
    }

    private Headers append(String name, String value) {
        if (size == names.length) {
            names = java.util.Arrays.copyOf(names, size * 2);
            values = java.util.Arrays.copyOf(values, size * 2);
        }
        names[size] = name.toLowerCase(Locale.ROOT);
        values[size++] = value;
        return this;
    }

    /** Removes every field of that name, then appends one. */
    public Headers set(String name, String value) {
        if (outgoing) Response.validate(name, value);      // before the old one is gone
        remove(name);
        return append(name, value);
    }

    public Headers remove(String name) {
        int w = 0;
        for (int i = 0; i < size; i++) {
            if (!names[i].equalsIgnoreCase(name)) { names[w] = names[i]; values[w++] = values[i]; }
        }
        for (int i = w; i < size; i++) { names[i] = null; values[i] = null; }
        size = w;
        return this;
    }

    private void check(int i) { if (i < 0 || i >= size) throw new IndexOutOfBoundsException(i); }

    @Override public String toString() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < size; i++) sb.append(names[i]).append(": ").append(values[i]).append('\n');
        return sb.toString();
    }
}
