package io.github.b077as.summer.processor;

import io.github.b077as.summer.processor.PageExpression.Value;
import io.github.b077as.summer.processor.PageParser.Element;
import io.github.b077as.summer.processor.PageParser.Literal;
import io.github.b077as.summer.processor.PageParser.Node;
import io.github.b077as.summer.processor.PageParser.Problem;
import io.github.b077as.summer.processor.PageParser.Text;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Turns the template of a {@code @View} into a Java class that writes the page. */
final class PageCompiler {
    static final String PACKAGE = "io.github.b077as.summer.pages.";
    static final String VIEW = PACKAGE + "View";
    private static final String RT = PageExpression.RT;
    private static final Set<String> DIRECTIVES = Set.of("sm-if", "sm-else", "sm-each", "sm-empty", "sm-match", "sm-case", "sm-show",
            "sm-fragment", "sm-modal", "sm-close", "sm-slot");
    private static final Set<String> ANIMATIONS = Set.of("animate", "set", "animatetransform", "animatemotion");
    private static final Set<String> ANIMATED = Set.of("attributename", "to", "from", "values", "by");
    private static final Set<String> URLS = Set.of("href", "src", "action", "formaction", "poster", "cite", "data", "background",
            "xlink:href", "ping", "hx-get", "hx-post", "hx-put", "hx-patch", "hx-delete", "hx-query",
            "hx-action", "hx-push-url", "hx-replace-url");
    // js: values, a filter in a trigger, or options that htmx takes over, and one of them may be the text of the answer
    private static final Set<String> CODE = Set.of("hx-trigger", "hx-vals", "hx-headers", "hx-config", "hx-status", "hx-boost", "hx-vars", "hx-request");
    private static final Set<String> FLAGS = Set.of("disabled", "checked", "selected", "readonly", "required", "multiple", "hidden",
            "open", "autofocus", "autoplay", "controls", "loop", "muted", "novalidate", "formnovalidate", "defer", "async",
            "reversed", "ismap", "itemscope", "inert");
    private static final List<String> SEO = List.of("title", "description", "image", "type", "site", "path", "noindex");
    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z0-9_-]+");
    /** What an expression reads as something else. */
    private static final Set<String> TAKEN = Set.of("and", "or", "not", "true", "false", "null", "user", "can", "is", "msg", "lang", "error", "url", "raw", "once");
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern ONCE = Pattern.compile("\\bonce\\s*\\(");
    private static final Pattern ATTRIBUTE = Pattern.compile("\\bm_([\\w$]+)");
    private static final Pattern ENTITY = Pattern.compile("&(?:#([0-9]{1,7})|#[xX]([0-9A-Fa-f]{1,6})|([A-Za-z][A-Za-z0-9]*));");
    /** An address whose host ends with a value, shown here as NUL. */
    private static final Pattern HOST = Pattern.compile("(?is)\\s*(?:https?:)?//[^/?#]*\0(?:[/?#:].*)?");

    private final ProcessingEnvironment env;
    private final Path output;

    private final StringBuilder code = new StringBuilder();
    private final StringBuilder literal = new StringBuilder();
    private final Set<String> fragments = new LinkedHashSet<>();
    private final Map<String, List<Node>> parsed = new HashMap<>();
    private final List<String> including = new ArrayList<>();
    private final int[] names = {0};
    private String template;
    private String theme = "";
    private PageMessages messages;
    private final Map<String, TypeElement> everywhere;
    /** Private fields of the page that nothing reads out. */
    private final Map<String, String> closed = new HashMap<>();
    /** Whether it writes full addresses, for which the application needs {@code web.url}. */
    private boolean addressed;
    /** Whether the element being written is inside {@code <head>}, and who writes its title. */
    private boolean head;
    private String titled;

    /** What names mean where an element stands, and what the caller put inside the component being written. */
    private record Context(Map<String, Value> scope, Map<String, Slot> slots) { }

    private record Slot(List<Node> nodes, Context context, String template, List<String> including) { }

    private PageCompiler(ProcessingEnvironment env, Path output, Map<String, TypeElement> everywhere) {
        this.env = env;
        this.output = output;
        this.everywhere = everywhere;
    }

    /** The class written for a view: next to it, so that it sees what the view sees. */
    static String generatedName(ProcessingEnvironment env, TypeElement view) {
        String pkg = env.getElementUtils().getPackageOf(view).getQualifiedName().toString();
        String name = view.getQualifiedName().toString();
        String flat = (pkg.isEmpty() ? name : name.substring(pkg.length() + 1)).replace('.', '_') + "_View";
        return pkg.isEmpty() ? flat : pkg + "." + flat;
    }

    static AnnotationMirror viewAnnotation(javax.lang.model.element.Element element) {
        for (AnnotationMirror m : element.getAnnotationMirrors()) {
            if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(VIEW)) return m;
        }
        return null;
    }

    /** The name an {@code @EveryPage} class has in templates, or null. */
    static String everyPage(javax.lang.model.element.Element element) {
        AnnotationMirror m = Annotations.find(element, PACKAGE + "EveryPage");
        return m == null ? null : String.valueOf(Annotations.value(m, "value"));
    }

    /** By the name each has in templates. What is wrong with one is reported on it. */
    static Map<String, TypeElement> everyPage(ProcessingEnvironment env, Iterable<TypeElement> types) {
        Map<String, TypeElement> out = new LinkedHashMap<>();
        for (TypeElement t : types) {
            String name = everyPage(t);
            if (name == null) continue;
            String wrong = null;
            if (!NAME.matcher(name).matches()) wrong = "\"" + name + "\" is not a name for templates: letters and digits";
            else if (TAKEN.contains(name)) wrong = name + " already means something in templates";
            else if (t.getAnnotation(io.github.b077as.summer.core.PerRequest.class) != null) wrong = "one object serves every page: take Provider<T> for per-request state";
            else if (out.containsKey(name) && !out.get(name).equals(t)) wrong = out.get(name).getSimpleName() + " is already called " + name;
            if (wrong != null) env.getMessager().printMessage(Diagnostic.Kind.ERROR, "@EveryPage: " + wrong, t);
            else out.put(name, t);
        }
        return out;
    }

    static void compile(ProcessingEnvironment env, Path output, TypeElement view, Map<String, TypeElement> everywhere) {
        var messager = env.getMessager();
        boolean page = view.getKind() == ElementKind.RECORD || view.getKind() == ElementKind.CLASS && !view.getModifiers().contains(Modifier.ABSTRACT);
        if (!page || !view.getTypeParameters().isEmpty()) {
            messager.printMessage(Diagnostic.Kind.ERROR, "@View goes on a class or a record, neither abstract nor generic", view);
            return;
        }
        PageCompiler compiler = new PageCompiler(env, output, everywhere);
        String path = "";
        for (var entry : viewAnnotation(view).getElementValues().entrySet()) {
            String value = String.valueOf(entry.getValue().getValue());
            if (entry.getKey().getSimpleName().contentEquals("value")) path = value;
            else compiler.theme = value.isEmpty() ? "" : value + "/";
        }
        try {
            compiler.messages = PageMessages.read(output);
            String source = compiler.generate(view, path);
            JavaFileObject file = env.getFiler().createSourceFile(generatedName(env, view), view);
            try (Writer w = file.openWriter()) {
                w.write(source);
            }
        } catch (PageMessages.Invalid i) {
            messager.printMessage(Diagnostic.Kind.ERROR, i.getMessage(), view);
        } catch (Problem p) {
            messager.printMessage(Diagnostic.Kind.ERROR, "templates/" + p.template + ".html:" + p.line + ": " + p.getMessage(), view);
        } catch (IOException e) {
            messager.printMessage(Diagnostic.Kind.ERROR, "cannot compile the view: " + e.getMessage(), view);
        }
    }

    private String generate(TypeElement view, String path) throws IOException {
        Map<String, Value> scope = new LinkedHashMap<>();
        Map<String, String> read = new LinkedHashMap<>();
        var expressions = new PageExpression(env, scope, "", "h", names);
        attributes(view).forEach((name, attribute) -> {
            free(name, path, 1);
            try {
                Value value = expressions.unwrapped(attribute.code(), attribute.type());
                read.put(name, value.code());
                scope.put(name, new Value("m_" + name, value.type()));
            } catch (IllegalArgumentException e) {
                throw new Problem(path, 1, name + e.getMessage().replaceFirst("^\\{}", ""));
            }
        });
        template = path;
        include(load(path, 1), new Context(scope, Map.of()));
        flush();
        // only what the template shows: a class may have methods that are not for it
        Set<String> used = new HashSet<>();
        Matcher local = ATTRIBUTE.matcher(code);
        while (local.find()) used.add(local.group(1));
        StringBuilder declarations = new StringBuilder();
        read.forEach((name, from) -> {
            if (used.contains(name)) declarations.append("        var m_").append(name).append(" = ").append(from).append(";\n");
        });

        String qualified = generatedName(env, view);
        int dot = qualified.lastIndexOf('.');
        String type = view.getQualifiedName().toString();
        StringBuilder set = new StringBuilder("java.util.Set.of(");
        for (String f : fragments) set.append(set.charAt(set.length() - 1) == '(' ? "" : ", ").append(WiringWriter.quote(f));
        set.append(')');
        String visibility = view.getModifiers().contains(Modifier.PUBLIC) ? "public " : "";
        return (dot < 0 ? "" : "package " + qualified.substring(0, dot) + ";\n\n")
                + "// written by summer-processor from templates/" + path + ".html\n"
                + "@SuppressWarnings(\"all\")\n"
                + visibility + "final class " + qualified.substring(dot + 1) + " {\n"
                + "    private static final java.util.Set<String> FRAGMENTS = " + set + ";\n"
                + "    private static final " + PACKAGE + "PageBundle MESSAGES = " + messages.bundle(qualified.substring(dot + 1)) + ";\n"
                + "    /** Whether it writes full addresses, for which the application needs web.url. */\n"
                + "    public static final boolean ADDRESSED = " + addressed + ";\n\n"
                + "    public static void render(io.github.b077as.summer.web.Call call, " + type + " model, " + PACKAGE + "PageViews app) {\n"
                + "        var h = new " + PACKAGE + "PageHtml(call, FRAGMENTS, MESSAGES, app);\n"
                + "        write(h, model);\n"
                + "        h.send(call.response());\n"
                + "    }\n\n"
                + "    /** The whole page as text, for an e-mail or a test. */\n"
                + "    public static String html(" + type + " model) {\n"
                + "        return html(model, java.util.Locale.ENGLISH);\n"
                + "    }\n\n"
                + "    /** As {@link #html(" + type + ")}, in a language of your choosing. */\n"
                + "    public static String html(" + type + " model, java.util.Locale locale) {\n"
                + "        var h = new " + PACKAGE + "PageHtml(locale, FRAGMENTS, MESSAGES);\n"
                + "        write(h, model);\n"
                + "        return h.toString();\n"
                + "    }\n\n"
                + "    private static void write(" + PACKAGE + "PageHtml h, " + type + " model) {\n"
                + declarations + code
                + "    }\n"
                + "}\n";
    }

    /** What a template may show of its page, by name: how to read it from {@code model}, and its type. */
    private Map<String, Value> attributes(TypeElement view) {
        Map<String, Value> out = new LinkedHashMap<>();
        if (view.getKind() == ElementKind.RECORD) {
            for (RecordComponentElement c : view.getRecordComponents()) {
                out.put(c.getSimpleName().toString(), new Value("model." + c.getSimpleName() + "()", c.getAccessor().getReturnType()));
            }
            return out;
        }
        var members = env.getElementUtils().getAllMembers(view);
        DeclaredType type = (DeclaredType) view.asType();
        List<ExecutableElement> methods = ElementFilter.methodsIn(members).stream().filter(PageCompiler::reads).toList();
        for (boolean getters : new boolean[] {false, true}) {          // as for any other object, total() comes before getTotal()
            for (ExecutableElement m : methods) {
                String called = m.getSimpleName().toString(), name = property(m);
                if (getters == name.equals(called)) continue;
                TypeMirror returns = ((ExecutableType) env.getTypeUtils().asMemberOf(type, m)).getReturnType();
                out.putIfAbsent(name, new Value("model." + called + "()", returns));
            }
        }
        for (VariableElement f : ElementFilter.fieldsIn(members)) {
            String name = f.getSimpleName().toString();
            if (f.getModifiers().contains(Modifier.STATIC) || out.containsKey(name)) continue;
            boolean near = env.getElementUtils().getPackageOf(f).equals(env.getElementUtils().getPackageOf(view));
            if (f.getModifiers().contains(Modifier.PUBLIC) || near && !f.getModifiers().contains(Modifier.PRIVATE)) {
                out.put(name, new Value("model." + name, env.getTypeUtils().asMemberOf(type, f)));
            }
        }
        for (TypeElement t = view; t != null; t = (TypeElement) env.getTypeUtils().asElement(t.getSuperclass())) {
            for (VariableElement f : ElementFilter.fieldsIn(t.getEnclosedElements())) {
                String name = f.getSimpleName().toString();
                if (!out.containsKey(name)) closed.put(name, t.getSimpleName() + "." + name + " needs a getter (Lombok's @Getter or @Data)");
            }
        }
        return out;
    }

    /** A method that says something about its object, and takes nothing. */
    private static boolean reads(ExecutableElement m) {
        String name = m.getSimpleName().toString();
        return m.getModifiers().contains(Modifier.PUBLIC) && !m.getModifiers().contains(Modifier.STATIC) && m.getParameters().isEmpty()
                && m.getTypeParameters().isEmpty() && m.getReturnType().getKind() != TypeKind.VOID
                && !((TypeElement) m.getEnclosingElement()).getQualifiedName().contentEquals("java.lang.Object")
                && !name.equals("toString") && !name.equals("hashCode");
    }

    /** {@code getTitle} and {@code isOpen} are title and open; any other method keeps its name. */
    private static String property(ExecutableElement m) {
        String name = m.getSimpleName().toString();
        String returns = m.getReturnType().toString();
        int prefix = name.startsWith("get") ? 3 : name.startsWith("is") && (returns.equals("boolean") || returns.equals("java.lang.Boolean")) ? 2 : 0;
        if (prefix == 0 || name.length() == prefix || Character.isLowerCase(name.charAt(prefix))) return name;
        return Character.toLowerCase(name.charAt(prefix)) + name.substring(prefix + 1);
    }

    // ---- files

    private Path file(String path) {
        Path file = output.resolve("templates").resolve(path + ".html").normalize();
        return file.startsWith(output.resolve("templates")) ? file : null;
    }

    private boolean exists(String path) {
        Path file = file(path);
        return file != null && Files.isRegularFile(file);
    }

    private List<Node> load(String path, int line) throws IOException {
        List<Node> known = parsed.get(path);
        if (known != null) return known;
        if (!exists(path)) {
            throw new Problem(template, line, "no template templates/" + path + ".html under src/main/resources");
        }
        List<Node> nodes = PageParser.parse(path, Files.readString(file(path), StandardCharsets.UTF_8));
        parsed.put(path, nodes);
        return nodes;
    }

    // ---- writing

    private void out(String text) { literal.append(text); }

    private void flush() {
        // a string constant holds 65535 bytes at most
        for (int i = 0; i < literal.length(); ) {
            int end = Math.min(literal.length(), i + 8000);
            if (end < literal.length() && Character.isHighSurrogate(literal.charAt(end - 1))) end--;
            code.append("        h.raw(").append(WiringWriter.quote(literal.substring(i, end))).append(");\n");
            i = end;
        }
        literal.setLength(0);
    }

    private void line(String statement) {
        flush();
        code.append("        ").append(statement).append('\n');
    }

    private PageExpression expression(String source, Context context) {
        return new PageExpression(env, context.scope, source, "h", names).messages(messages).closed(closed).everywhere(everywhere, () -> addressed = true);
    }

    /** A name in a template means one thing: nothing may hide what every page has. */
    private void free(String name, String where, int at) {
        TypeElement other = everywhere.get(name);
        if (other != null) throw new Problem(where, at, name + " is what every page has from " + other.getSimpleName() + ": choose another name");
    }

    private static String decode(String s) {
        return s.indexOf('&') < 0 ? s : ENTITY.matcher(s).replaceAll(m -> Matcher.quoteReplacement(character(m)));
    }

    /** What an entity stands for, or the entity itself when it is not one of these. */
    private static String character(MatchResult entity) {
        if (entity.group(3) == null) {
            int code = entity.group(1) != null ? Integer.parseInt(entity.group(1)) : Integer.parseInt(entity.group(2), 16);
            return code > 0 && Character.isValidCodePoint(code) ? Character.toString(code) : "\uFFFD";
        }
        return switch (entity.group(3)) {
            case "lt" -> "<";
            case "gt" -> ">";
            case "quot" -> "\"";
            case "apos" -> "'";
            case "amp" -> "&";
            case "nbsp" -> "\u00a0";
            case "colon" -> ":";
            default -> entity.group();
        };
    }

    private Value value(String source, Context context, int at) {
        try {
            return expression(decode(source), context).value();
        } catch (IllegalArgumentException e) {
            throw new Problem(template, at, e.getMessage());
        }
    }

    private String condition(String source, Context context, int at) {
        if (source == null || source.isBlank()) throw new Problem(template, at, "a condition is missing");
        try {
            PageExpression e = expression(decode(source), context);
            return e.condition();
        } catch (IllegalArgumentException e) {
            throw new Problem(template, at, e.getMessage());
        }
    }

    /** Literal text and expressions, in turn. An expression keeps its braces off. */
    private record Piece(boolean expression, String text, int line) { }

    private List<Piece> pieces(String s, int at) {
        List<Piece> out = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        int line = at;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && s.charAt(i + 1) == '{') {
                text.append('{');
                i++;
            } else if (c == '{') {
                char quote = 0;
                int end = i + 1;
                for (; end < s.length(); end++) {
                    char d = s.charAt(end);
                    if (quote != 0) quote = d == quote ? 0 : quote;
                    else if (d == '\'' || d == '"') quote = d;
                    else if (d == '}') break;
                }
                if (end >= s.length()) throw new Problem(template, line, "{ without a closing }; write \\{ for a brace that is only text");
                if (!text.isEmpty()) out.add(new Piece(false, text.toString(), line));
                text.setLength(0);
                out.add(new Piece(true, s.substring(i + 1, end), line));
                i = end;
            } else {
                if (c == '\n') line++;
                text.append(c);
            }
        }
        if (!text.isEmpty()) out.add(new Piece(false, text.toString(), line));
        return out;
    }

    /** What a text or an attribute may show: single values, never a whole object with everything in it. */
    private Value shown(Value v, int at) {
        if (!PageExpression.single(v.type())) {
            throw new Problem(template, at, "cannot print a " + PageExpression.named(v.type()) + ": print one of its fields");
        }
        return v;
    }

    private void text(String s, Context context, int at) {
        for (Piece p : pieces(s, at)) {
            if (!p.expression) {
                // one that starts no tag here must not start one with the value or the element that follows it
                out(p.text.replace("<", "&lt;"));
            } else if (p.text.strip().startsWith("raw(") && p.text.strip().endsWith(")")) {
                String inner = p.text.strip();
                if (ONCE.matcher(inner).find()) throw new Problem(template, p.line, "raw() is for markup of the application: what once() shows comes from the browser");
                Value v = shown(value(inner.substring(4, inner.length() - 1), context, p.line), p.line);
                line("h.unescaped(" + v.code() + ");");
            } else {
                line("h.text(" + shown(value(p.text, context, p.line), p.line).code() + ");");
            }
        }
    }

    // ---- nodes

    private static boolean blank(Node n) {
        return n instanceof Text t && t.text().isBlank() || n instanceof Literal l && l.text().startsWith("<!--");
    }

    private static int following(List<Node> nodes, int from, String directive) {
        for (int j = from + 1; j < nodes.size(); j++) {
            if (blank(nodes.get(j))) continue;
            return nodes.get(j) instanceof Element e && e.attributes().containsKey(directive) ? j : -1;
        }
        return -1;
    }

    /** Refuses directives that this place would not carry out: a condition that is left out shows what it was to hide. */
    private void only(Element e, String directive, String... others) {
        for (String other : others) {
            if (e.attributes().containsKey(other)) {
                throw new Problem(template, e.line(), directive + " and " + other + " on one element: put one of them on an element inside it");
            }
        }
    }

    private void include(List<Node> nodes, Context context) throws IOException {
        for (int i = 0; i < nodes.size(); i++) {
            switch (nodes.get(i)) {
                case Text t -> text(t.text(), context, t.line());
                case Literal l -> out(l.text());
                case Element e when e.name().equalsIgnoreCase("params") -> { }
                case Element e when e.attributes().containsKey("sm-each") -> {
                    only(e, "sm-each", "sm-else", "sm-empty", "sm-case");
                    int empty = following(nodes, i, "sm-empty");
                    if (empty >= 0) only((Element) nodes.get(empty), "sm-empty", "sm-if", "sm-else", "sm-each", "sm-case");
                    each(e, empty < 0 ? null : (Element) nodes.get(empty), context);
                    if (empty >= 0) i = empty;
                }
                case Element e when e.attributes().containsKey("sm-if") && !e.attributes().containsKey("sm-else") -> {
                    only(e, "sm-if", "sm-empty", "sm-case");
                    line("if (" + condition(e.attributes().get("sm-if"), context, e.line()) + ") {");
                    element(e, context);
                    line("}");
                    for (int next = following(nodes, i, "sm-else"); next >= 0; next = following(nodes, i, "sm-else")) {
                        Element other = (Element) nodes.get(next);
                        only(other, "sm-else", "sm-each", "sm-empty", "sm-case");
                        String when = other.attributes().containsKey("sm-if")
                                ? "if (" + condition(other.attributes().get("sm-if"), context, other.line()) + ") " : "";
                        line("else " + when + "{");
                        element(other, context);
                        line("}");
                        i = next;
                        if (when.isEmpty()) break;
                    }
                }
                case Element e -> {
                    if (e.attributes().containsKey("sm-else")) throw new Problem(template, e.line(), "sm-else follows an element with sm-if");
                    if (e.attributes().containsKey("sm-empty")) throw new Problem(template, e.line(), "sm-empty follows an element with sm-each");
                    if (e.attributes().containsKey("sm-case")) throw new Problem(template, e.line(), "sm-case is inside an element with sm-match");
                    element(e, context);
                }
            }
        }
    }

    private void each(Element e, Element empty, Context context) throws IOException {
        String spec = e.attributes().get("sm-each");
        int colon = spec == null ? -1 : spec.indexOf(':');
        String[] variables = colon < 0 ? new String[0] : spec.substring(0, colon).split(",");
        if (variables.length < 1 || variables.length > 2) throw new Problem(template, e.line(), "write sm-each=\"item : list\"");
        for (int v = 0; v < variables.length; v++) {
            variables[v] = variables[v].strip();
            if (!NAME.matcher(variables[v]).matches()) throw new Problem(template, e.line(), "not a name: " + variables[v]);
            free(variables[v], template, e.line());
        }
        Value list = value(spec.substring(colon + 1), context, e.line());
        Value item;
        try {
            var expressions = expression("", context);
            item = expressions.unwrapped("e" + names[0]++, expressions.elementOf(list.type()));
        } catch (IllegalArgumentException x) {
            throw new Problem(template, e.line(), x.getMessage());
        }
        int n = names[0]++;
        Map<String, Value> scope = new LinkedHashMap<>(context.scope);
        String raw = "r" + n;
        // the item itself may be an Optional: give it a local of its own after unwrapping
        String local = "l" + n;
        scope.put(variables[0], new Value(local, item.type()));
        if (variables.length == 2) scope.put(variables[1], new Value("i" + n, env.getElementUtils().getTypeElement("java.lang.Integer").asType()));
        line("{");
        line("int c" + n + " = 0;");
        // a local, so that its type is known: a call inside each(...) would leave Java several overloads to choose from
        line("var a" + n + " = " + list.code() + ";");
        line("for (var " + raw + " : " + RT + ".each(a" + n + ")) {");
        line("var " + local + " = " + (item.code().startsWith("e") ? raw : RT + ".opt(" + raw + ")") + ";");
        line("final int i" + n + " = c" + n + "++;");
        Context inner = new Context(scope, context.slots);
        String when = e.attributes().get("sm-if");
        if (when != null) line("if (" + condition(when, inner, e.line()) + ") {");
        element(e, inner);
        if (when != null) line("}");
        line("}");
        if (empty != null) {
            line("if (c" + n + " == 0) {");
            element(empty, context);
            line("}");
        }
        line("}");
    }

    private void element(Element e, Context context) throws IOException {
        String tag = e.name().toLowerCase(Locale.ROOT);
        for (String attribute : e.attributes().keySet()) {
            // SM-IF as well: HTML does not mind the case, so somebody may write it, and it would do nothing
            if (attribute.regionMatches(true, 0, "sm-", 0, 3) && !DIRECTIVES.contains(attribute) && !attribute.startsWith("sm-class.")) {
                throw new Problem(template, e.line(), "unknown attribute " + attribute);
            }
        }
        if (tag.equals("block") || tag.equals("slot") || tag.startsWith("sm-")) {
            for (String attribute : e.attributes().keySet()) {
                if (attribute.startsWith("sm-class.") || Set.of("sm-show", "sm-modal", "sm-close").contains(attribute)) {
                    throw new Problem(template, e.line(), attribute + " needs a real element: <" + e.name() + "> writes no tag of its own");
                }
            }
        }
        String fragment = fragment(e);
        if (fragment != null) {
            fragments.add(fragment);
            line("h.enter(" + WiringWriter.quote(fragment) + ");");
        }
        if (tag.equals("slot")) slot(e, context);
        else if (tag.startsWith("sm-")) component(e, context);
        else if (tag.equals("block")) content(e, context);
        else if (tag.equals("script") && javascript(e)) script(e, context);
        else if (tag.equals("script") && "application/ld+json".equalsIgnoreCase(e.attributes().get("type")) && !e.children().isEmpty()) data(e, context);
        else {
            if (head && tag.equals("title")) titled("<title>", e.line());
            start(e, context);
            boolean outside = head;
            head |= tag.equals("head");
            content(e, context);
            head = outside;
            if (!PageParser.VOID.contains(tag)) out("</" + e.name() + ">");
        }
        if (fragment != null) line("h.exit();");
    }

    private String fragment(Element e) {
        if (!e.attributes().containsKey("sm-fragment")) return null;
        String name = e.attributes().get("sm-fragment");
        if (name == null) name = e.attributes().get("id");
        if (name == null || name.isBlank() || name.indexOf('{') >= 0) {
            throw new Problem(template, e.line(), "sm-fragment needs a fixed name, or a fixed id on the same element");
        }
        return name;
    }

    private void content(Element e, Context context) throws IOException {
        String match = e.attributes().get("sm-match");
        if (match != null) match(e, match, context);
        else include(e.children(), context);
    }

    private void match(Element e, String source, Context context) throws IOException {
        Value subject = value(source, context, e.line());
        var expressions = expression("", context);
        TypeElement constants = expressions.enumOf(subject.type());
        String local = "s" + names[0]++;
        line("{");
        line("Object " + local + " = " + subject.code() + ";");
        Set<String> covered = new LinkedHashSet<>();
        Element otherwise = null;
        String branch = "if";
        for (Node node : e.children()) {
            if (blank(node)) continue;
            if (!(node instanceof Element child)) throw new Problem(template, node.line(), "sm-match holds only elements with sm-case or sm-else");
            if (child.attributes().containsKey("sm-else")) {
                only(child, "sm-else", "sm-if", "sm-each", "sm-empty", "sm-case");
                otherwise = child;
                continue;
            }
            String wanted = child.attributes().get("sm-case");
            if (wanted == null) throw new Problem(template, child.line(), "sm-match holds only elements with sm-case or sm-else");
            only(child, "sm-case", "sm-if", "sm-each", "sm-empty");
            Value against;
            if (constants != null) {
                if (!expressions.isConstant(constants, wanted)) {
                    throw new Problem(template, child.line(), constants.getSimpleName() + " has no constant " + wanted);
                }
                against = expressions.constant(constants, wanted);
            } else {
                against = value(wanted, context, child.line());
            }
            if (!covered.add(wanted)) throw new Problem(template, child.line(), "the case " + wanted + " appears twice");
            line(branch + " (" + RT + ".eq(" + local + ", " + against.code() + ")) {");
            element(child, context);
            line("}");
            branch = "else if";
        }
        if (otherwise != null) {
            line(branch.equals("if") ? "{" : "else {");
            element(otherwise, context);
            line("}");
        } else if (constants != null) {
            List<String> missing = new ArrayList<>();
            for (var c : constants.getEnclosedElements()) {
                if (c.getKind() == ElementKind.ENUM_CONSTANT && !covered.contains(c.getSimpleName().toString())) {
                    missing.add(c.getSimpleName().toString());
                }
            }
            if (!missing.isEmpty()) {
                throw new Problem(template, e.line(), "sm-match misses " + String.join(", ", missing) + ": add the case, or an element with sm-else");
            }
        }
        line("}");
    }

    // ---- start tags

    private static boolean forbidden(Element e, String attribute) {
        return attribute.startsWith("on") || attribute.startsWith("hx-on") || attribute.equals("style") || attribute.equals("srcdoc")
                || CODE.contains(attribute)
                || e.name().equalsIgnoreCase("meta") && (attribute.equals("http-equiv")
                        || attribute.equals("content") && e.attributes().keySet().stream().anyMatch("http-equiv"::equalsIgnoreCase))
                // an SVG animation writes attributes: to="javascript:..." on a link's href runs like any other
                || ANIMATIONS.contains(e.name().toLowerCase(Locale.ROOT)) && ANIMATED.contains(attribute);
    }

    private void start(Element e, Context context) {
        out("<" + e.name());
        List<String[]> classes = new ArrayList<>();
        e.attributes().forEach((name, value) -> {
            if (name.startsWith("sm-class.")) {
                String type = name.substring("sm-class.".length());
                if (!CLASS_NAME.matcher(type).matches()) throw new Problem(template, e.line(), "not a class name: " + type);
                classes.add(new String[]{type, condition(value, context, e.line())});
            }
        });
        boolean classWritten = false;
        for (var entry : e.attributes().entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            if (name.startsWith("sm-")) continue;
            if (name.equalsIgnoreCase("class") && !classes.isEmpty()) {
                classes(value, classes, context, e.line());
                classWritten = true;
                continue;
            }
            attribute(e, name, value, context);
        }
        if (!classes.isEmpty() && !classWritten) classes("", classes, context, e.line());
        if (e.attributes().containsKey("sm-modal")) out(" data-sm-modal");
        if (e.attributes().containsKey("sm-close")) out(" data-sm-close");
        if (e.attributes().containsKey("sm-show")) {
            line("if (!(" + condition(e.attributes().get("sm-show"), context, e.line()) + ")) h.raw(\" hidden\");");
        }
        out(">");
    }

    private void classes(String fixed, List<String[]> conditional, Context context, int at) {
        if (fixed == null || fixed.isBlank()) {          // then there may be none at all
            if (conditional.size() == 1) {
                line("if (" + conditional.getFirst()[1] + ") h.raw(\" class=\\\"" + conditional.getFirst()[0] + "\\\"\");");
                return;
            }
            StringJoiner names = new StringJoiner(" + ", "h.classes(", ");");
            for (String[] c : conditional) names.add("(" + c[1] + " ? \" " + c[0] + "\" : \"\")");
            line(names.toString());
            return;
        }
        out(" class=\"");
        attributeValue(fixed, context, at);
        for (String[] c : conditional) line("if (" + c[1] + ") h.raw(\" " + c[0] + "\");");
        out("\"");
    }

    private void attributeValue(String value, Context context, int at) {
        for (Piece p : pieces(value, at)) {
            if (!p.expression) out(p.text.replace("\"", "&quot;"));
            else line("h.text(" + shown(value(p.text, context, p.line), p.line).code() + ");");
        }
    }

    /** Whether a value after this text could make it {@code js:}, which htmx runs. */
    private static boolean startsCode(String text) {
        return Stream.of("js:", "javascript:").anyMatch(code -> text.startsWith(code) || code.startsWith(text));
    }

    private void attribute(Element e, String name, String value, Context context) {
        if (name.indexOf('{') >= 0) throw new Problem(template, e.line(), "an attribute name cannot be dynamic");
        // htmx 2 said with this what htmx 4 says with hx-ignore: without a value it now does nothing
        String plain = name.toLowerCase(Locale.ROOT).replaceFirst("^data-", "");
        if ((plain.equals("hx-disable") || plain.startsWith("hx-disable:")) && (value == null || value.isBlank())) {
            throw new Problem(template, e.line(), "hx-disable says what is switched off while a request runs, such as hx-disable=\"this\". "
                    + "To have htmx leave an element and all inside alone, use hx-ignore");
        }
        if (value == null) {
            out(" " + name);
            return;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.startsWith("data-hx-")) lower = lower.substring(5);
        // hx-get:inherited, hx-vals:append and hx-status:4xx are judged by the name before the colon
        if (lower.startsWith("hx-") && lower.indexOf(':') > 0) lower = lower.substring(0, lower.indexOf(':'));
        List<Piece> pieces = pieces(value, e.line());
        boolean dynamic = pieces.stream().anyMatch(Piece::expression);
        if (!dynamic) {
            out(" " + name + "=\"");
            attributeValue(value, context, e.line());
            out("\"");
            return;
        }
        if (forbidden(e, lower)) {
            throw new Problem(template, e.line(), "a value inside " + name + " could run as code: use a data- attribute, "
                    + "or // @page in a script (write \\{ for a brace that is only text)");
        }
        if (e.name().equalsIgnoreCase("script") && Set.of("src", "href", "xlink:href").contains(lower) && anywhere(pieces)) {
            throw new Problem(template, e.line(), "a script address starts with a fixed path, such as src=\"/js/{name}.js\"");
        }
        if (e.name().equalsIgnoreCase("base") && lower.equals("href") && anywhere(pieces)) {
            throw new Problem(template, e.line(), "every address in the page follows this one, scripts too: it starts with a fixed path");
        }
        boolean confirm = lower.equals("hx-confirm");
        if (confirm && !pieces.getFirst().expression && startsCode(decode(pieces.getFirst().text))) {
            throw new Problem(template, e.line(), "a value inside " + name + " could run as code: htmx runs what follows js:");
        }
        boolean url = URLS.contains(lower);
        if (pieces.size() == 1) {
            Value v = value(pieces.getFirst().text, url ? addresses(context) : context, e.line());
            if (FLAGS.contains(lower)) line("h.flag(" + WiringWriter.quote(name) + ", " + v.code() + ");");
            else line("h." + (url ? "url" : confirm ? "confirm" : "attribute") + "(" + WiringWriter.quote(name) + ", " + shown(v, e.line()).code() + ");");
            return;
        }
        if (!url) {
            out(" " + name + "=\"" + (confirm && pieces.getFirst().expression ? " " : ""));      // see PageHtml.confirm
            attributeValue(value, context, e.line());
            out("\"");
            return;
        }
        List<String> values = new ArrayList<>();
        for (Piece p : pieces) if (p.expression) values.add(shown(value(p.text, context, p.line), p.line).code());
        line("h.attribute(" + WiringWriter.quote(name) + ", " + PACKAGE + "PageHtml.safeUrl(" + address(pieces, values, context) + "));");
    }

    /**
     * The code for an address of several pieces, the {@code values} of its expressions already worked out. A value that starts it is
     * its base; one that comes later is only data.
     */
    private String address(List<Piece> pieces, List<String> values, Context context) {
        Piece first = pieces.getFirst();
        StringBuilder rest = new StringBuilder("\"\"");
        int next = first.expression ? 1 : 0;
        for (Piece p : pieces.subList(next, pieces.size())) {
            rest.append(" + ").append(p.expression ? PACKAGE + "PageHtml.part(" + values.get(next++) + ")" : WiringWriter.quote(decode(p.text)));
        }
        if (first.expression) {
            String base = mentionsAddress(first.text, context) ? value(first.text, addresses(context), first.line).code() : values.getFirst();
            return PACKAGE + "PageHtml.from(" + RT + ".str(" + base + "), " + rest + ")";
        }
        // "/{a}/{b}" without an a would be //b, which is another site
        return decode(first.text).equals("/") ? PACKAGE + "PageHtml.local(" + rest + ")" : rest.toString();
    }

    /** The same names where an address is written: what a component was given counts with its values encoded. */
    private static Context addresses(Context context) {
        if (context.scope.values().stream().allMatch(v -> v.address() == null)) return context;
        Map<String, Value> scope = new LinkedHashMap<>(context.scope);
        scope.replaceAll((name, v) -> v.address() == null ? v : new Value(v.address(), v.type()));
        return new Context(scope, context.slots);
    }

    /** Whether one of the names in it means something else in an address. Too often yes does no harm. */
    private static boolean mentionsAddress(String expression, Context context) {
        Matcher word = NAME.matcher(expression);
        while (word.find()) {
            Value v = context.scope.get(word.group());
            if (v != null && v.address() != null) return true;
        }
        return false;
    }

    /** Whether a value decides which site an address leads to. */
    private static boolean anywhere(List<Piece> pieces) {
        StringBuilder address = new StringBuilder();
        for (Piece p : pieces) address.append(p.expression ? "\0" : decode(p.text));
        return pieces.getFirst().expression || HOST.matcher(address).matches();
    }

    // ---- components and slots

    private void component(Element e, Context context) throws IOException {
        String name = e.name().substring(3).toLowerCase(Locale.ROOT);
        String path = !theme.isEmpty() && exists(theme + name) ? theme + name : "components/" + name;
        if (!exists(path) && name.equals("pager")) {
            pager(e, context);
            return;
        }
        if (!exists(path) && name.equals("seo")) {
            seo(e, context);
            return;
        }
        List<Node> nodes = load(path, e.line());
        if (including.contains(path)) throw new Problem(template, e.line(), "a component includes itself: " + name);

        Map<String, String> declared = new LinkedHashMap<>();
        Set<String> required = new LinkedHashSet<>();
        for (Node n : nodes) {
            if (n instanceof Element p && p.name().equalsIgnoreCase("params")) {
                p.attributes().forEach((k, v) -> {
                    free(k, path, p.line());
                    declared.put(k, v);
                    if (v == null) required.add(k);
                });
            }
        }
        Map<String, Value> scope = new LinkedHashMap<>();
        line("{");
        for (var entry : e.attributes().entrySet()) {
            String param = entry.getKey();
            if (param.startsWith("sm-")) continue;
            if (!declared.containsKey(param)) {
                throw new Problem(template, e.line(), "<" + e.name() + "> has no parameter " + param + "; its <params> names: "
                        + String.join(", ", declared.keySet()));
            }
            scope.put(param, argument(entry.getValue(), context, e.line()));
        }
        for (var entry : declared.entrySet()) {
            String param = entry.getKey();
            if (scope.containsKey(param)) continue;
            if (required.contains(param)) throw new Problem(template, e.line(), "<" + e.name() + "> needs " + param);
            scope.put(param, argument(entry.getValue(), new Context(Map.of(), Map.of()), e.line()));
        }

        Map<String, List<Node>> filled = new LinkedHashMap<>();
        for (Node child : e.children()) {
            String slot = child instanceof Element c && c.attributes().containsKey("sm-slot") ? c.attributes().get("sm-slot") : "";
            filled.computeIfAbsent(slot, k -> new ArrayList<>()).add(child);
        }
        Map<String, Slot> slots = new LinkedHashMap<>();
        filled.forEach((slot, list) -> {
            if (!list.stream().allMatch(PageCompiler::blank)) slots.put(slot, new Slot(list, context, template, List.copyOf(including)));
        });

        String caller = template;
        template = path;
        including.add(path);
        include(nodes, new Context(scope, slots));
        including.removeLast();
        template = caller;
        line("}");
    }

    /** What a component is given: a value kept in a local, so it is worked out once. */
    private Value argument(String source, Context context, int at) {
        var expressions = expression("", context);
        if (source == null) return local(new Value("Boolean.TRUE", expressions.type("java.lang.Boolean")));
        List<Piece> pieces = pieces(source, at);
        if (pieces.size() == 1 && pieces.getFirst().expression) {
            String whole = pieces.getFirst().text;
            Value v = local(value(whole, context, at));
            return mentionsAddress(whole, context) ? new Value(v.code(), v.type(), value(whole, addresses(context), at).code()) : v;
        }
        StringBuilder text = new StringBuilder("\"\"");
        List<String> values = new ArrayList<>();
        for (Piece p : pieces) {
            // what a component gets is text, not markup: an entity left in it would be shown as it is written
            Matcher left = ENTITY.matcher(p.expression ? "" : p.text);
            while (left.find()) {
                if (character(left).equals(left.group())) throw new Problem(template, p.line, "write the character itself instead of " + left.group());
            }
            if (p.expression) {
                values.add(local(shown(value(p.text, context, p.line), p.line)).code());
                text.append(" + ").append(RT).append(".str(").append(values.getLast()).append(")");
            } else {
                text.append(" + ").append(WiringWriter.quote(decode(p.text)));
            }
        }
        Value given = local(new Value(text.toString(), expressions.type("java.lang.String")));
        return values.isEmpty() ? given : new Value(given.code(), given.type(), address(pieces, values, context));
    }

    private Value local(Value v) {
        String name = "p" + names[0]++;
        line("var " + name + " = " + v.code() + ";");
        return new Value(name, v.type());
    }

    private void slot(Element e, Context context) throws IOException {
        String name = e.attributes().getOrDefault("name", "");
        Slot slot = context.slots.get(name);
        if (slot == null) {
            include(e.children(), context);
            return;
        }
        String here = template;
        List<String> inside = List.copyOf(including);
        template = slot.template;
        // written by the caller, so what counts as including itself is what the caller is in: a box may hold a box
        including.clear();
        including.addAll(slot.including);
        include(slot.nodes, slot.context);
        including.clear();
        including.addAll(inside);
        template = here;
    }

    private void pager(Element e, Context context) {
        String of = e.attributes().get("of");
        if (of == null || !of.startsWith("{") || !of.endsWith("}")) throw new Problem(template, e.line(), "write <sm-pager of=\"{page}\"/>");
        Value page = value(of.substring(1, of.length() - 1), context, e.line());
        if (!expression("", context).assignable(page.type(), "io.github.b077as.summer.core.Page")) throw new Problem(template, e.line(), "of= takes a Page");
        String target = e.attributes().get("target");
        line("h.pager(" + page.code() + ", " + (target == null ? "null" : WiringWriter.quote(target)) + ");");
    }

    private void titled(String by, int at) {
        if (titled != null && !titled.equals(by)) throw new Problem(template, at, "the page has its title twice: <sm-seo> writes the <title> too");
        titled = by;
    }

    private void seo(Element e, Context context) {
        if (!head) throw new Problem(template, e.line(), "<sm-seo> belongs in <head>");
        titled("<sm-seo>", e.line());
        if (!e.children().stream().allMatch(PageCompiler::blank)) throw new Problem(template, e.line(), "<sm-seo> holds nothing: write other tags after it");
        for (String attribute : e.attributes().keySet()) {
            if (!attribute.startsWith("sm-") && !SEO.contains(attribute)) {
                throw new Problem(template, e.line(), "<sm-seo> has no " + attribute + "; it has: " + String.join(", ", SEO));
            }
        }
        if (e.attributes().get("title") == null) throw new Problem(template, e.line(), "<sm-seo> needs title: what a search result is called");
        addressed = true;
        StringJoiner values = new StringJoiner(", ", "h.seo(", ");");
        for (String attribute : SEO) {
            String source = e.attributes().get(attribute);
            if (attribute.equals("noindex")) {
                List<Piece> pieces = source == null ? List.of() : pieces(source, e.line());
                if (source != null && (pieces.size() != 1 || !pieces.getFirst().expression)) {
                    throw new Problem(template, e.line(), "write noindex alone, or noindex=\"{condition}\"");
                }
                values.add(source == null ? String.valueOf(e.attributes().containsKey(attribute)) : condition(pieces.getFirst().text, context, e.line()));
            } else if (source == null) {
                if (e.attributes().containsKey(attribute)) throw new Problem(template, e.line(), attribute + " has no value");
                values.add("null");
            } else {
                values.add(joined(source, attribute.equals("image") || attribute.equals("path"), context, e.line()));
            }
        }
        line(values.toString());
    }

    /** An attribute of {@code <sm-seo>} as one value; in an address what comes later is only data, as in any other. */
    private String joined(String source, boolean address, Context context, int at) {
        List<Piece> pieces = pieces(source, at);
        if (address && !pieces.isEmpty() && !pieces.getFirst().expression && !decode(pieces.getFirst().text).matches("(?s)(/|https?://).*")) {
            throw new Problem(template, at, source + " is not an address of this site: it starts with /");
        }
        if (pieces.size() == 1 && pieces.getFirst().expression) {
            return shown(value(pieces.getFirst().text, address ? addresses(context) : context, at), at).code();
        }
        List<String> values = new ArrayList<>();
        StringBuilder text = new StringBuilder("\"\"");
        for (Piece p : pieces) {
            if (!p.expression) text.append(" + ").append(WiringWriter.quote(decode(p.text)));
            else {
                values.add(shown(value(p.text, context, p.line), p.line).code());
                text.append(" + ").append(RT).append(".str(").append(values.getLast()).append(")");
            }
        }
        return address && !values.isEmpty() ? address(pieces, values, context) : text.toString();
    }

    /** What search engines read about the page. */
    private void data(Element e, Context context) {
        start(e, context);
        Literal body = (Literal) e.children().getFirst();
        PageData.compile(template, body.line(), body.text(), (source, at) -> shown(value(source, context, at), at), expression("", context), names,
                this::out, this::line);
        out("</" + e.name() + ">");
    }

    // ---- scripts

    private static boolean javascript(Element e) {
        String type = e.attributes().get("type");
        return !e.attributes().containsKey("src") && (type == null || type.isEmpty() || type.equalsIgnoreCase("module")
                || type.equalsIgnoreCase("text/javascript"));
    }

    private void script(Element e, Context context) {
        start(e, context);
        if (!e.children().isEmpty()) {
            Literal body = (Literal) e.children().getFirst();
            int written = 0;
            String js = body.text();
            for (PageScript.Marker marker : PageScript.markers(template, body.line(), js)) {
                out(js.substring(written, marker.from()));
                value(marker, context);
                written = marker.to();
            }
            out(js.substring(written));
        }
        out("</" + e.name() + ">");
    }

    private void value(PageScript.Marker marker, Context context) {
        String[] path = (marker.path() == null ? marker.variable() : marker.path()).split("\\.");
        Value v = context.scope.get(path[0]);
        if (v == null && everywhere.containsKey(path[0])) v = expression("", context).everywhere(path[0]);
        if (v == null) {
            throw new Problem(template, marker.line(), "// @page: the page has no " + path[0] + "; it has: " + String.join(", ", context.scope.keySet()));
        }
        var expressions = expression("", context);
        var json = new PageJson(env, expressions, names, this::line, this::out, template, marker.line());
        for (int i = 1; i < path.length; i++) {
            String variable = "v" + names[0]++;
            if (json.secret(v.type(), path[i])) {
                throw new Problem(template, marker.line(), "// @page: " + marker.path() + " is hidden from JSON and is never sent");
            }
            try {
                Value member = expressions.member(v.type(), path[i], null, variable);
                v = new Value(RT + ".get(" + v.code() + ", " + variable + " -> " + member.code() + ")", member.type());
            } catch (IllegalArgumentException x) {
                throw new Problem(template, marker.line(), "// @page: " + x.getMessage());
            }
        }
        json.write(v, marker.sample(), String.join(".", path));
    }
}
