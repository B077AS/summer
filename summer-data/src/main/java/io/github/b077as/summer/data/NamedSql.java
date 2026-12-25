package io.github.b077as.summer.data;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Turns {@code :name} into JDBC's {@code ?}, leaving alone what is inside quotes and comments, and {@code ::} casts.
 *
 * @param writes whether it surely changes data or tables
 */
record NamedSql(String sql, List<Object> values, boolean writes) {
    private static final Pattern NOT_IN = Pattern.compile("(?is).*\\bnot(\\s+|\\s*\\([^()]*\\b)in\\s*\\([^()]*");

    /** Where the text quoted by {@code $$} or {@code $tag$} at {@code i} ends, or 0 if no such quote starts there. */
    static int dollarQuoted(String text, int i) {
        if (i > 0 && Character.isJavaIdentifierPart(text.charAt(i - 1))) return 0;
        int open = i + 1;
        while (open < text.length() && (Character.isLetter(text.charAt(open)) || text.charAt(open) == '_'
                || open > i + 1 && Character.isDigit(text.charAt(open)))) open++;
        if (open >= text.length() || text.charAt(open) != '$') return 0;
        String tag = text.substring(i, open + 1);
        int close = text.indexOf(tag, open + 1);
        return close < 0 ? text.length() : close + tag.length();
    }

    /** A statement without lists, already parsed: the JDBC text, the name behind each ? and how many names there are. */
    private record Parsed(String sql, String[] names, int distinct, boolean writes) { }

    /** Bounded: code that builds its SQL text anew each time must not fill the memory. */
    private static final int REMEMBERED = 2000;
    private static final Map<String, Parsed> PARSED = new java.util.concurrent.ConcurrentHashMap<>();

    private static final Pattern WRITES = Pattern.compile(
            "(?is)[\\s(]*(insert|update|delete|merge|replace|truncate|create|alter|drop)\\b.*"
            + "|[\\s(]*with\\b.*\\b((insert(\\s+or\\s+\\w+)?|replace)\\s+into|delete\\s+from|merge\\s+into|update\\b.*\\bset)\\b.*");

    private static boolean writes(String bare) { return WRITES.matcher(bare).matches(); }

    static NamedSql of(String text, Map<String, Object> bound) {
        boolean plain = true;
        for (Object value : bound.values()) if (value instanceof Collection<?>) plain = false;
        Parsed known = plain ? PARSED.get(text) : null;
        if (known != null && known.distinct() == bound.size()) {
            Object[] values = new Object[known.names().length];
            boolean all = true;
            for (int i = 0; i < values.length; i++) {
                values[i] = bound.get(known.names()[i]);
                if (values[i] == null && !bound.containsKey(known.names()[i])) all = false;
            }
            // anything that does not fit goes the long way, which says what is wrong
            if (all) return new NamedSql(known.sql(), java.util.Arrays.asList(values), known.writes());
        }
        List<String> order = new ArrayList<>();
        StringBuilder out = new StringBuilder(text.length());
        StringBuilder bare = new StringBuilder(text.length());        // without quotes and comments
        List<Object> values = new ArrayList<>();
        var unused = new java.util.LinkedHashSet<>(bound.keySet());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : 0;
            int end = -1;
            if (c == '\'' || c == '"' || c == '`') {
                end = i + 1;
                while (end < text.length() && text.charAt(end) != c) end++;
                end = Math.min(text.length(), end + 1);
            } else if (c == '-' && next == '-') {
                end = text.indexOf('\n', i);
                if (end < 0) end = text.length();
            } else if (c == '/' && next == '*') {
                end = text.indexOf("*/", i + 2);
                end = end < 0 ? text.length() : end + 2;
            } else if (c == '$' && dollarQuoted(text, i) > 0) {
                end = dollarQuoted(text, i);
            } else if (c == ':' && next == ':') {
                end = i + 2;
            }
            if (end >= 0) {
                out.append(text, i, end);
                bare.append(' ');
                i = end;
                continue;
            }
            if (c != ':' || !Character.isJavaIdentifierStart(next)) {
                if (c == '?' && next == '?') {       // how PostgreSQL's driver is told of an operator that has a ?
                    out.append("??");
                    i += 2;
                    continue;
                }
                if (c == '?') throw new DataException("write :name, not ? (and ?? for an operator with a ?), in: " + text);
                out.append(c);
                bare.append(c);
                i++;
                continue;
            }
            int stop = i + 1;
            while (stop < text.length() && Character.isJavaIdentifierPart(text.charAt(stop))) stop++;
            String name = text.substring(i + 1, stop);
            if (!bound.containsKey(name)) throw new DataException("nothing is bound to :" + name + " in: " + text);
            unused.remove(name);
            order.add(name);
            Object value = bound.get(name);
            if (value instanceof Collection<?> many) {
                if (many.isEmpty()) {
                    // in (null) matches nothing, which is right; not in (null) matches nothing too, which is not
                    if (NOT_IN.matcher(out).matches()) throw new DataException("not in (:" + name + ") with an empty list, in: " + text);
                    out.append('?');
                    values.add(null);
                } else {
                    String comma = "";
                    for (Object one : many) {
                        out.append(comma).append('?');
                        values.add(one);
                        comma = ", ";
                    }
                }
            } else {
                out.append('?');
                values.add(value);
            }
            i = stop;
        }
        if (!unused.isEmpty()) throw new DataException("the SQL has no :" + unused.iterator().next() + ": " + text);
        String sql = out.toString();
        boolean writes = writes(bare.toString());
        if (plain && PARSED.size() < REMEMBERED) PARSED.put(text, new Parsed(sql, order.toArray(String[]::new), bound.size(), writes));
        return new NamedSql(sql, values, writes);
    }
}
