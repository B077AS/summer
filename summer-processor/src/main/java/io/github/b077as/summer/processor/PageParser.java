package io.github.b077as.summer.processor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads a template into a tree. Stricter than a browser, on purpose: every element that is not void is closed, in order, so
 * that what a {@code sm-if} covers is never a guess.
 */
final class PageParser {
    static final Set<String> VOID = Set.of("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta",
            "source", "track", "wbr");

    sealed interface Node permits Element, Text, Literal { int line(); }

    /** Text in which {@code {...}} is an expression. */
    record Text(String text, int line) implements Node { }

    /** Written as it is: comments, the doctype, the content of script and style. */
    record Literal(String text, int line) implements Node { }

    /** An attribute's value is null when it has none, as in {@code <input disabled>}. */
    record Element(String name, Map<String, String> attributes, List<Node> children, int line) implements Node { }

    static final class Problem extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final String template;
        final int line;

        Problem(String template, int line, String message) {
            super(message);
            this.template = template;
            this.line = line;
        }
    }

    private final String template;
    private final String s;
    private int i;

    private int foreign;                // inside <svg> or <math>, where /> does close an element

    private PageParser(String template, String s) {
        this.template = template;
        this.s = s;
    }

    static List<Node> parse(String template, String source) {
        PageParser parser = new PageParser(template, source.startsWith("\uFEFF") ? source.substring(1) : source);
        List<Node> nodes = parser.nodes(null, 0);
        return nodes;
    }

    private Problem problem(int at, String message) { return new Problem(template, line(at), message); }

    private int line(int at) {
        int line = 1;
        for (int k = 0; k < at && k < s.length(); k++) if (s.charAt(k) == '\n') line++;
        return line;
    }

    private boolean at(String text) { return s.regionMatches(true, i, text, 0, text.length()); }

    private static boolean nameChar(char c) { return Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.' || c == ':'; }

    private List<Node> nodes(String open, int openedAt) {
        List<Node> out = new ArrayList<>();
        int text = i;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '{') {                     // a '<' inside an expression does not start a tag
                i = skipExpression(i);
                continue;
            }
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '{') {
                i += 2;
                continue;
            }
            if (c != '<') {
                i++;
                continue;
            }
            if (at("<!--")) {
                flush(out, text, i);
                int end = s.indexOf("-->", i + 4);
                if (end < 0) throw problem(i, "this comment is never closed");
                out.add(new Literal(s.substring(i, end + 3), line(i)));
                i = text = end + 3;
            } else if (at("<!")) {
                flush(out, text, i);
                int end = s.indexOf('>', i);
                if (end < 0) throw problem(i, "this declaration is never closed");
                out.add(new Literal(s.substring(i, end + 1), line(i)));
                i = text = end + 1;
            } else if (at("</")) {
                flush(out, text, i);
                int start = i;
                i += 2;
                String name = name();
                space();
                if (i >= s.length() || s.charAt(i) != '>') throw problem(start, "broken closing tag");
                i++;
                if (!name.equalsIgnoreCase(open)) {
                    throw problem(start, open == null ? "</" + name + "> closes nothing"
                            : "</" + name + "> where </" + open + "> (line " + line(openedAt) + ") was expected");
                }
                return out;
            } else if (i + 1 < s.length() && Character.isLetter(s.charAt(i + 1))) {
                flush(out, text, i);
                out.add(element());
                text = i;
            } else {
                i++;
            }
        }
        if (open != null) throw problem(openedAt, "<" + open + "> is never closed");
        flush(out, text, i);
        return out;
    }

    private void flush(List<Node> out, int from, int to) {
        if (to > from) out.add(new Text(s.substring(from, to), line(from)));
    }

    /** From an opening brace to after its closing one, quotes respected. */
    private int skipExpression(int from) {
        char quote = 0;
        for (int k = from + 1; k < s.length(); k++) {
            char c = s.charAt(k);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '}') {
                return k + 1;
            } else if (c == '{' || c == '\n') {
                break;
            }
        }
        throw problem(from, "{ without a closing } on the same line; write \\{ for a brace that is only text");
    }

    private String name() {
        int start = i;
        while (i < s.length() && nameChar(s.charAt(i))) i++;
        return s.substring(start, i);
    }

    private void space() {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
    }

    private Element element() {
        int start = i;
        i++;
        String name = name();
        Map<String, String> attributes = new LinkedHashMap<>();
        boolean selfClosing = false;
        while (true) {
            space();
            if (i >= s.length()) throw problem(start, "<" + name + " is never closed");
            if (s.charAt(i) == '>') {
                i++;
                break;
            }
            if (at("/>")) {
                i += 2;
                selfClosing = true;
                break;
            }
            int at = i;
            while (i < s.length() && !Character.isWhitespace(s.charAt(i)) && "=>/\"'<".indexOf(s.charAt(i)) < 0) i++;
            if (i == at) throw problem(i, "unexpected " + s.charAt(i) + " in <" + name + ">");
            String attribute = s.substring(at, i);
            String value = null;
            space();
            if (i < s.length() && s.charAt(i) == '=') {
                i++;
                space();
                value = value(start, name);
            }
            if (attributes.putIfAbsent(attribute, value) != null) throw problem(at, attribute + " appears twice");
        }
        int line = line(start);
        String lower = name.toLowerCase(Locale.ROOT);
        if (selfClosing || VOID.contains(lower)) {
            // browsers ignore the slash of <div/>: only void elements and our own tags may be written that way
            if (selfClosing && !VOID.contains(lower) && foreign == 0 && !lower.equals("svg") && !lower.startsWith("sm-") && !lower.equals("slot") && !lower.equals("params")) {
                throw problem(start, "<" + name + "/> is not closed in HTML: write <" + name + "></" + name + ">");
            }
            return new Element(name, attributes, List.of(), line);
        }
        if (lower.equals("script") || lower.equals("style") || lower.equals("textarea") || lower.equals("title")) {
            int end = i;
            while (end < s.length() && !s.regionMatches(true, end, "</" + lower, 0, lower.length() + 2)) end++;
            if (end >= s.length()) throw problem(start, "<" + name + "> is never closed");
            String content = s.substring(i, end);
            boolean literal = lower.equals("script") || lower.equals("style");
            Node child = literal ? new Literal(content, line(i)) : new Text(content, line(i));
            i = end + 2;
            name();
            space();
            if (i >= s.length() || s.charAt(i) != '>') throw problem(end, "broken closing tag");
            i++;
            return new Element(name, attributes, content.isEmpty() ? List.of() : List.of(child), line);
        }
        boolean drawing = lower.equals("svg") || lower.equals("math");
        if (drawing) foreign++;
        List<Node> children = nodes(name, start);
        if (drawing) foreign--;
        return new Element(name, attributes, children, line);
    }

    private String value(int start, String element) {
        if (i >= s.length()) throw problem(start, "<" + element + " is never closed");
        char quote = s.charAt(i);
        if (quote == '"' || quote == '\'') {
            int from = ++i;
            while (i < s.length() && s.charAt(i) != quote) {
                // quotes inside an expression belong to it
                if (s.charAt(i) == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '{') i += 2;
                else if (s.charAt(i) == '{') i = skipExpression(i);
                else i++;
            }
            if (i >= s.length()) throw problem(start, "an attribute of <" + element + "> is never closed");
            return s.substring(from, i++);
        }
        int from = i;
        while (i < s.length() && !Character.isWhitespace(s.charAt(i)) && s.charAt(i) != '>') {
            if (s.charAt(i) == '{') i = skipExpression(i);
            else i++;
        }
        return s.substring(from, i);
    }
}
