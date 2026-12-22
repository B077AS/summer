package io.github.b077as.summer.data;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Turns {@code :name} into JDBC's {@code ?}, leaving alone what is inside quotes and comments, and {@code ::} casts. */
record NamedSql(String sql, List<Object> values) {
    private static final Pattern NOT_IN = Pattern.compile("(?is).*\\bnot\\s+in\\s*\\(\\s*");

    static NamedSql of(String text, Map<String, Object> bound) {
        StringBuilder out = new StringBuilder(text.length());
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
            } else if (c == '$' && next == '$') {
                end = text.indexOf("$$", i + 2);
                end = end < 0 ? text.length() : end + 2;
            } else if (c == ':' && next == ':') {
                end = i + 2;
            }
            if (end >= 0) {
                out.append(text, i, end);
                i = end;
                continue;
            }
            if (c != ':' || !Character.isJavaIdentifierStart(next)) {
                if (c == '?') throw new DataException("write :name, not ?, in: " + text);
                out.append(c);
                i++;
                continue;
            }
            int stop = i + 1;
            while (stop < text.length() && Character.isJavaIdentifierPart(text.charAt(stop))) stop++;
            String name = text.substring(i + 1, stop);
            if (!bound.containsKey(name)) throw new DataException("nothing is bound to :" + name + " in: " + text);
            unused.remove(name);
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
        return new NamedSql(out.toString(), values);
    }
}
