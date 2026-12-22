package io.github.b077as.summer.processor;

import io.github.b077as.summer.processor.PageParser.Problem;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds {@code // @page} in a script. The script is read far enough to know a comment from text inside a string, a template
 * literal or a regular expression.
 */
final class PageScript {
    /** The sample written in the script: its shape says what is sent. */
    sealed interface Sample {
        record Anything() implements Sample { }
        record Text() implements Sample { }
        record Numeric() implements Sample { }
        record Bool() implements Sample { }
        record Items(Sample element) implements Sample { }
        record Fields(Map<String, Sample> fields) implements Sample { }
    }

    /** {@code from} to {@code to} is the sample, to be replaced. */
    record Marker(int from, int to, String variable, String path, Sample sample, int line) { }

    private static final Pattern MARK = Pattern.compile("//[ \\t]*@([A-Za-z-]+)(?:[ \\t]+(\\S+))?[ \\t]*");
    private static final Pattern DECLARATION = Pattern.compile("\\s*(?:const|let|var)\\s+([A-Za-z_$][A-Za-z0-9_$]*)\\s*=\\s*");
    private static final Pattern PATH = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*");
    private static final Pattern NUMBER = Pattern.compile("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?");
    private static final Pattern STRING = Pattern.compile("\"(\\\\.|[^\"\\\\\n])*\"|'(\\\\.|[^'\\\\\n])*'|`(\\\\.|[^`\\\\$])*`");
    private static final Pattern KEY = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");

    private final String template;
    private final int first;
    private final String js;
    private int i;

    private PageScript(String template, int first, String js) {
        this.template = template;
        this.first = first;
        this.js = js;
    }

    static List<Marker> markers(String template, int line, String js) { return new PageScript(template, line, js).find(); }

    private Problem problem(int at, String message) {
        int line = first;
        for (int k = 0; k < at && k < js.length(); k++) if (js.charAt(k) == '\n') line++;
        return new Problem(template, line, message);
    }

    private List<Marker> find() {
        List<Marker> out = new ArrayList<>();
        // each entry is the brace depth at which a ${ of a template literal was opened
        var templates = new ArrayDeque<Integer>();
        int depth = 0;
        char last = 0;          // the last meaningful character, to tell a division from a regular expression
        String word = "";
        while (i < js.length()) {
            char c = js.charAt(i);
            char d = i + 1 < js.length() ? js.charAt(i + 1) : 0;
            if (c == '/' && d == '/') {
                int end = js.indexOf('\n', i);
                if (end < 0) end = js.length();
                int start = js.lastIndexOf('\n', i) + 1;
                Matcher m = MARK.matcher(js.substring(i, end).stripTrailing());
                if (js.substring(start, i).isBlank() && m.matches()) {
                    if (m.group(1).equals("page")) {
                        out.add(marker(end, m.group(2)));
                        last = '"';
                        continue;
                    }
                    if (near(m.group(1), "page")) throw problem(i, "// @" + m.group(1) + ": did you mean // @page?");
                }
                i = end;
                continue;
            }
            if (c == '/' && d == '*') {
                int end = js.indexOf("*/", i + 2);
                i = end < 0 ? js.length() : end + 2;
                continue;
            }
            if (c == '"' || c == '\'') {
                for (i++; i < js.length() && js.charAt(i) != c && js.charAt(i) != '\n'; i++) if (js.charAt(i) == '\\') i++;
                i++;
                last = '"';
                continue;
            }
            if (c == '`' || c == '}' && !templates.isEmpty() && templates.peek() == depth) {
                if (c == '}') templates.pop();
                boolean opened = false;
                for (i++; i < js.length() && js.charAt(i) != '`'; i++) {
                    if (js.charAt(i) == '\\') {
                        i++;
                    } else if (js.startsWith("${", i)) {
                        templates.push(depth);
                        i++;
                        opened = true;
                        break;
                    }
                }
                i++;
                last = opened ? '(' : '"';
                continue;
            }
            if (c == '/' && (last == 0 || "(,=:[!&|?{};+-*%<>~^}".indexOf(last) >= 0
                    || word.equals("return") || word.equals("typeof") || word.equals("case"))) {
                boolean set = false;
                for (i++; i < js.length() && js.charAt(i) != '\n' && (set || js.charAt(i) != '/'); i++) {
                    if (js.charAt(i) == '\\') i++;
                    else if (js.charAt(i) == '[') set = true;
                    else if (js.charAt(i) == ']') set = false;
                }
                i++;
                last = '"';
                word = "";
                continue;
            }
            if (Character.isJavaIdentifierPart(c)) {
                int start = i;
                while (i < js.length() && Character.isJavaIdentifierPart(js.charAt(i))) i++;
                word = js.substring(start, i);
                last = 'a';
                continue;
            }
            if (c == '{') depth++;
            if (c == '}') depth--;
            if (!Character.isWhitespace(c)) {
                last = c;
                word = "";
            }
            i++;
        }
        return out;
    }

    private Marker marker(int after, String path) {
        int at = i;
        if (path != null && !PATH.matcher(path).matches()) throw problem(at, "// @page takes a name or a path such as user.currency");
        Matcher m = DECLARATION.matcher(js).region(after, js.length());
        if (!m.lookingAt()) throw problem(at, "// @page goes on the line above a const, let or var that has a value");
        i = m.end();
        int from = i;
        Sample sample = sample(0);
        int to = i;
        while (i < js.length() && (js.charAt(i) == ' ' || js.charAt(i) == '\t' || js.charAt(i) == '\r')) i++;
        if (i < js.length() && js.charAt(i) != ';' && js.charAt(i) != '\n' && !js.startsWith("//", i)) {
            throw problem(i, "the value under // @page is only a sample: a plain value, nothing computed");
        }
        i = to;
        int line = problem(at, "").line;
        return new Marker(from, to, m.group(1), path, sample, line);
    }

    private void space() {
        while (i < js.length()) {
            if (Character.isWhitespace(js.charAt(i))) {
                i++;
            } else if (js.startsWith("//", i)) {
                while (i < js.length() && js.charAt(i) != '\n') i++;
            } else if (js.startsWith("/*", i)) {
                int end = js.indexOf("*/", i + 2);
                i = end < 0 ? js.length() : end + 2;
            } else {
                return;
            }
        }
    }

    private String match(Pattern pattern) {
        Matcher m = pattern.matcher(js).region(i, js.length());
        if (!m.lookingAt()) return null;
        i = m.end();
        return m.group();
    }

    private boolean eat(char c) {
        space();
        if (i >= js.length() || js.charAt(i) != c) return false;
        i++;
        return true;
    }

    private Sample sample(int depth) {
        if (depth > 20) throw problem(i, "the sample is nested too deeply");
        if (eat('{')) {
            var fields = new LinkedHashMap<String, Sample>();
            while (!eat('}')) {
                space();
                String key = match(KEY);
                if (key == null) {
                    String quoted = match(STRING);
                    if (quoted == null) throw problem(i, "expected a field name in the sample");
                    key = quoted.substring(1, quoted.length() - 1);
                }
                if (!eat(':')) throw problem(i, "expected : in the sample");
                fields.put(key, sample(depth + 1));
                if (!eat(',')) {
                    if (!eat('}')) throw problem(i, "expected } in the sample");
                    break;
                }
            }
            return new Sample.Fields(fields);
        }
        if (eat('[')) {
            Sample element = null;
            while (!eat(']')) {
                Sample next = sample(depth + 1);
                if (element == null) element = next;
                if (!eat(',')) {
                    if (!eat(']')) throw problem(i, "expected ] in the sample");
                    break;
                }
            }
            return new Sample.Items(element == null ? new Sample.Anything() : element);
        }
        space();
        if (match(STRING) != null) return new Sample.Text();
        if (match(NUMBER) != null) return new Sample.Numeric();
        String word = match(KEY);
        if ("true".equals(word) || "false".equals(word)) return new Sample.Bool();
        if ("null".equals(word)) return new Sample.Anything();
        throw problem(i, "the value under // @page is only a sample: a plain value, nothing computed");
    }

    /** One typo away: a letter changed, added, dropped, or two swapped. */
    private static boolean near(String a, String b) {
        int[][] d = new int[a.length() + 1][b.length() + 1];
        for (int x = 0; x <= a.length(); x++) d[x][0] = x;
        for (int y = 0; y <= b.length(); y++) d[0][y] = y;
        for (int x = 1; x <= a.length(); x++) {
            for (int y = 1; y <= b.length(); y++) {
                d[x][y] = Math.min(Math.min(d[x - 1][y] + 1, d[x][y - 1] + 1), d[x - 1][y - 1] + (a.charAt(x - 1) == b.charAt(y - 1) ? 0 : 1));
                if (x > 1 && y > 1 && a.charAt(x - 1) == b.charAt(y - 2) && a.charAt(x - 2) == b.charAt(y - 1)) {
                    d[x][y] = Math.min(d[x][y], d[x - 2][y - 2] + 1);
                }
            }
        }
        return d[a.length()][b.length()] == 1;
    }
}
