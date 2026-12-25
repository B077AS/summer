package io.github.b077as.summer.processor;

import io.github.b077as.summer.processor.PageExpression.Value;
import io.github.b077as.summer.processor.PageParser.Problem;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The JSON of a {@code <script type="application/ld+json">}, which search engines read. It is JSON as anywhere, except that
 * {@code {...}} inside a string is an expression. A member or an item with a missing value is left out.
 */
final class PageData {
    /** Works out an expression at a line of the template: a value that may be shown. */
    interface Expressions { Value value(String source, int line); }

    private sealed interface Json {
        /** Written as it is. */
        record Fixed(String text) implements Json { }
        /** A string with expressions in it: each part is its code, or a constant. */
        record Computed(List<Object> parts) implements Json { }
        record Fields(Map<String, Json> members) implements Json { }
        record Items(List<Json> items) implements Json { }
    }

    private final String template;
    private final String s;
    private final Expressions expressions;
    private final PageExpression types;
    private final int[] names;
    private int line;
    private int i;

    private PageData(String template, int line, String s, Expressions expressions, PageExpression types, int[] names) {
        this.template = template;
        this.line = line;
        this.s = s;
        this.expressions = expressions;
        this.types = types;
        this.names = names;
    }

    /** @param out takes text of the page, @param statement a line of Java */
    static void compile(String template, int line, String s, Expressions expressions, PageExpression types, int[] names,
                        Consumer<String> out, Consumer<String> statement) {
        PageData data = new PageData(template, line, s, expressions, types, names);
        data.space();
        char first = data.peek();
        if (first != '{' && first != '[') throw data.problem("structured data is a JSON object, or a list of them");
        Json json = data.json();
        data.space();
        if (data.i < s.length()) throw data.problem("unexpected " + data.peek() + " after the JSON");
        data.write(json, out, statement);
    }

    // ---- reading

    private Problem problem(String message) { return new Problem(template, line, "application/ld+json: " + message); }

    private char peek() { return i < s.length() ? s.charAt(i) : 0; }

    private void space() {
        for (; i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0; i++) if (s.charAt(i) == '\n') line++;
    }

    private Json json() {
        space();
        char c = peek();
        if (c == '{') return fields();
        if (c == '[') return items();
        if (c == '"') return string();
        int start = i;
        while (i < s.length() && ",]} \t\r\n".indexOf(s.charAt(i)) < 0) i++;
        String word = s.substring(start, i);
        if (word.matches("true|false|null|-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?")) return new Json.Fixed(word);
        throw problem(word.isEmpty() ? "a value is missing" : "not JSON: " + word + (word.startsWith("/") ? " (JSON has no comments)" : ""));
    }

    private Json fields() {
        Map<String, Json> members = new LinkedHashMap<>();
        i++;
        space();
        if (peek() == '}') {
            i++;
            return new Json.Fields(members);
        }
        while (true) {
            space();
            if (peek() == '}') throw problem("a comma too many before }");
            if (peek() != '"') throw problem("a name in quotes is expected; outside quotes a brace is JSON, not an expression");
            if (!(string() instanceof Json.Fixed key)) throw problem("a name cannot be an expression");
            space();
            if (peek() != ':') throw problem("a : is expected after " + key.text());
            i++;
            if (members.putIfAbsent(key.text(), json()) != null) throw problem(key.text() + " appears twice");
            space();
            if (peek() == '}') break;
            if (peek() != ',') throw problem("a , or } is expected after " + key.text());
            i++;
        }
        i++;
        return new Json.Fields(members);
    }

    private Json items() {
        List<Json> items = new ArrayList<>();
        i++;
        space();
        if (peek() == ']') {
            i++;
            return new Json.Items(items);
        }
        while (true) {
            space();
            if (peek() == ']') throw problem("a comma too many before ]");
            items.add(json());
            space();
            if (peek() == ']') break;
            if (peek() != ',') throw problem("a , or ] is expected");
            i++;
        }
        i++;
        return new Json.Items(items);
    }

    private Json string() {
        List<Object> parts = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        i++;
        while (true) {
            if (i >= s.length() || s.charAt(i) == '\n') throw problem("a text is never closed");
            char c = s.charAt(i++);
            if (c == '"') break;
            if (c < 0x20) throw problem("a text holds a control character: write it as \\t or \\u0000");
            if (c == '{') {
                if (!text.isEmpty()) parts.add(text.toString());
                text.setLength(0);
                parts.add(expressions.value(expression(), line));
            } else if (c == '\\') {
                text.append(escape());
            } else {
                text.append(c);
            }
        }
        if (parts.isEmpty()) return new Json.Fixed(quote(text.toString()));
        if (!text.isEmpty()) parts.add(text.toString());
        return new Json.Computed(parts);
    }

    /** From after its brace to after its closing one. */
    private String expression() {
        int start = i;
        boolean quoted = false;
        for (; i < s.length() && s.charAt(i) != '\n'; i++) {
            char c = s.charAt(i);
            if (c == '\'') quoted = !quoted;
            else if (c == '"') throw problem("inside an expression write text as '...'");
            else if (c == '}' && !quoted) return s.substring(start, i++);
        }
        throw problem("{ without a closing }; write \\{ for a brace that is only text");
    }

    private char escape() {
        char c = i < s.length() ? s.charAt(i++) : 0;
        return switch (c) {
            case '"', '\\', '/', '{' -> c;
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> {
                if (i + 4 > s.length() || !s.substring(i, i + 4).matches("[0-9A-Fa-f]{4}")) throw problem("\\u needs four hexadecimal digits");
                i += 4;
                yield (char) Integer.parseInt(s.substring(i - 4, i), 16);
            }
            default -> throw problem("\\" + c + " is not an escape of JSON");
        };
    }

    // ---- writing

    /** As {@code PageHtml} writes text into a script: nothing in it can end the element. */
    static String quote(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20 || c == '<' || c == '>' || c == '&' || c == 0x2028 || c == 0x2029) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    private void write(Json json, Consumer<String> out, Consumer<String> statement) {
        switch (json) {
            case Json.Fixed fixed -> out.accept(fixed.text());
            case Json.Fields fields -> {
                out.accept("{");
                Commas commas = new Commas(fields.members().values(), out, statement);
                fields.members().forEach((name, value) -> commas.member(name + ":", value));
                out.accept("}");
            }
            case Json.Items items -> {
                out.accept("[");
                Commas commas = new Commas(items.items(), out, statement);
                items.items().forEach(value -> commas.member("", value));
                out.accept("]");
            }
            case Json.Computed c -> throw new IllegalStateException("written by its container: " + c);
        }
    }

    /** Writes members that may turn out to be missing, with a comma between those that are there. */
    private final class Commas {
        private final Consumer<String> out;
        private final Consumer<String> statement;
        private final String any = "f" + names[0]++;
        private boolean certain;            // one has been written for sure, so a comma always comes first
        private boolean started;

        Commas(Iterable<Json> all, Consumer<String> out, Consumer<String> statement) {
            this.out = out;
            this.statement = statement;
            for (Json first : all) {
                if (first instanceof Json.Computed) statement.accept("boolean " + any + " = false;");
                break;
            }
        }

        void member(String name, Json value) {
            if (!(value instanceof Json.Computed computed)) {
                if (certain) out.accept(",");
                else if (started) statement.accept("if (" + any + ") h.raw(\",\");");
                certain = started = true;
                out.accept(name);
                write(value, out, statement);
                return;
            }
            String local = "t" + names[0]++;
            boolean plain = computed.parts().size() == 1 && computed.parts().getFirst() instanceof Value v
                    && (types.isNumber(v.type()) || types.isBoolean(v.type()));
            statement.accept((plain ? "Object " : "String ") + local + " = " + PageExpression.RT + (plain ? ".given(" : ".whole(") + String.join(", ",
                    computed.parts().stream().map(p -> p instanceof Value v ? "(Object) " + v.code() : WiringWriter.quote((String) p)).toList()) + ");");
            statement.accept("if (" + local + " != null) {");
            if (certain) out.accept(",");
            else {
                if (started) statement.accept("if (" + any + ") h.raw(\",\");");
                statement.accept(any + " = true;");
            }
            started = true;
            out.accept(name);
            statement.accept("h." + (plain ? "jsValue(" : "jsText(") + local + ");");
            statement.accept("}");
        }
    }
}
