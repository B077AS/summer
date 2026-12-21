package io.github.b077as.summer.processor;

import io.github.b077as.json.processor.NativeHints;

import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** Turns the methods of {@code @Controller} classes into route registrations: how each parameter is bound, checked at build time. */
final class Routes {
    static final String WEB = "io.github.b077as.summer.web.";
    static final String CONTROLLER = WEB + "Controller";
    static final String ROUTER = WEB + "Router";
    private static final String HTTP = "io.github.b077as.summer.http.";
    private static final List<String> VERBS = List.of("Get", "Post", "Put", "Patch", "Delete");
    private static final Pattern VARIABLE = Pattern.compile("\\{([A-Za-z_$][A-Za-z0-9_$]*)}");

    private final Graph graph;
    private final WiringWriter writer;
    private final NativeHints hints;
    private final Map<String, String> taken = new HashMap<>();

    Routes(Graph graph, WiringWriter writer, NativeHints hints) {
        this.graph = graph;
        this.writer = writer;
        this.hints = hints;
    }

    private static AnnotationMirror annotation(Element e, String qualifiedName) {
        for (AnnotationMirror m : e.getAnnotationMirrors()) {
            if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(qualifiedName)) return m;
        }
        return null;
    }

    static boolean isController(Element e) { return annotation(e, CONTROLLER) != null; }

    private static String value(AnnotationMirror m) {
        return m.getElementValues().values().stream().findFirst().map(v -> String.valueOf(v.getValue())).orElse("");
    }

    static boolean isRoute(ExecutableElement method) {
        return VERBS.stream().anyMatch(v -> annotation(method, WEB + v) != null);
    }

    /** The registrations for one controller, as statements on {@code router}. */
    String register(Node controller) {
        TypeElement type = controller.typeElement;
        String prefix = value(annotation(type, CONTROLLER));
        StringBuilder out = new StringBuilder();
        int found = 0;
        for (ExecutableElement method : ElementFilter.methodsIn(type.getEnclosedElements())) {
            for (String verb : VERBS) {
                AnnotationMirror mapping = annotation(method, WEB + verb);
                if (mapping == null) continue;
                found++;
                route(controller, method, verb.toUpperCase(java.util.Locale.ROOT), join(prefix, value(mapping)), out);
            }
        }
        if (found == 0) graph.error(type, "@Controller " + type.getSimpleName() + " has no @Get, @Post, @Put, @Patch or @Delete method");
        return out.toString();
    }

    private static String join(String prefix, String path) {
        StringBuilder out = new StringBuilder();
        for (String part : new String[]{prefix, path}) {
            if (part.isEmpty() || part.equals("/")) continue;
            if (!part.startsWith("/")) out.append('/');
            out.append(part);
        }
        return out.isEmpty() ? "/" : out.toString();
    }

    private void route(Node controller, ExecutableElement method, String verb, String path, StringBuilder out) {
        if (method.getModifiers().contains(Modifier.PRIVATE) || method.getModifiers().contains(Modifier.STATIC)
                || (!method.getModifiers().contains(Modifier.PUBLIC) && !graph.samePackage(method))) {
            graph.error(method, "a route method must be a visible instance method: not private or static, and public outside the application's package");
            return;
        }
        Set<String> variables = new LinkedHashSet<>();
        StringBuilder shape = new StringBuilder(verb);
        for (String segment : path.substring(1).split("/", -1)) {
            var m = VARIABLE.matcher(segment);
            if (m.matches()) {
                if (!variables.add(m.group(1))) graph.error(method, "{" + m.group(1) + "} appears twice in " + path);
                shape.append("/{}");
            } else {
                if (segment.indexOf('{') >= 0 || segment.indexOf('}') >= 0 || segment.indexOf('?') >= 0) {
                    graph.error(method, path + ": a segment is either plain text or exactly {name}");
                }
                shape.append('/').append(segment);
            }
        }
        String where = controller.typeElement.getSimpleName() + "." + method.getSimpleName() + "()";
        String previous = taken.putIfAbsent(shape.toString(), where);
        if (previous != null) graph.error(method, "two routes for " + verb + " " + path + ": " + previous + " and " + where);

        StringJoiner arguments = new StringJoiner(", ", "(", ")");
        Set<String> unused = new LinkedHashSet<>(variables);
        boolean body = false;
        boolean takesResponse = false;
        for (VariableElement p : method.getParameters()) {
            String name = p.getSimpleName().toString();
            TypeMirror t = p.asType();
            String raw = graph.types.erasure(t).toString();
            AnnotationMirror header = annotation(p, WEB + "Header");
            if (header != null) {
                if (raw.equals("java.lang.String")) arguments.add("call.header(" + WiringWriter.quote(value(header)) + ")");
                else if (raw.equals("java.util.Optional") && is(argument(t), "java.lang.String")) {
                    arguments.add("call.optionalHeader(" + WiringWriter.quote(value(header)) + ")");
                } else graph.error(p, "@Header binds a String or an Optional<String>");
            } else if (raw.equals(HTTP + "Request")) {
                arguments.add("call.request()");
            } else if (raw.equals(HTTP + "Response")) {
                takesResponse = true;
                arguments.add("call.response()");
            } else if (variables.contains(name)) {
                unused.remove(name);
                String converter = scalar(t);
                if (converter == null) graph.error(p, "a path variable must be a String, number, boolean, enum, UUID or Duration");
                arguments.add("call.path(" + WiringWriter.quote(name) + ", " + converter + ".parse())");
            } else if (scalar(t) != null) {
                arguments.add("call.query(" + WiringWriter.quote(name) + ", " + scalar(t) + ".parse())");
            } else if (raw.equals("java.util.Optional") && scalar(argument(t)) != null) {
                arguments.add("call.optionalQuery(" + WiringWriter.quote(name) + ", " + scalar(argument(t)) + ".parse())");
            } else if (raw.equals("java.util.List") && scalar(argument(t)) != null) {
                arguments.add("call.queryList(" + WiringWriter.quote(name) + ", " + scalar(argument(t)) + ".parse())");
            } else if (verb.equals("GET") || verb.equals("DELETE")) {
                graph.error(p, "cannot bind " + graph.simple(t) + " " + name + ": " + verb + " has no body. Use a scalar, Optional or List "
                        + "for the query string, {" + name + "} in the path, or @Header");
            } else if (body) {
                graph.error(p, "only one parameter can be the body");
            } else if (t.getKind() != TypeKind.DECLARED && t.getKind() != TypeKind.ARRAY) {
                graph.error(p, "cannot bind " + t);
            } else {
                body = true;
                hints.add(t);
                arguments.add("(" + writer.type(t) + ") call.body(" + typeExpression(t, p) + ")");
            }
        }
        for (String variable : unused) graph.error(method, "path variable {" + variable + "} has no parameter named " + variable);

        String invocation = controller.field + "." + method.getSimpleName() + arguments;
        TypeMirror returns = method.getReturnType();
        String statement;
        if (returns.getKind() == TypeKind.VOID) {
            statement = invocation + ";" + (takesResponse ? "" : " call.noContent();");
        } else if (is(returns, "java.lang.String")) {
            statement = "call.text(" + invocation + ");";
        } else if (graph.types.erasure(returns).toString().startsWith(HTTP)) {
            graph.error(method, "a route cannot return " + graph.simple(returns) + ": take Response as a parameter and fill it");
            return;
        } else if (graph.types.erasure(returns).toString().equals("java.util.Optional")) {
            hints.add(argument(returns));
            statement = "call.json(" + invocation + ".orElseThrow(() -> new " + WEB + "NotFound(\"not found\")));";
        } else {
            hints.add(returns);
            statement = "call.json(" + invocation + ");";
        }
        out.append("        router.add(").append(HTTP).append("Method.").append(verb).append(", ").append(WiringWriter.quote(path))
                .append(", call -> {\n            ").append(statement).append("\n        });\n");
    }

    private String scalar(TypeMirror t) {
        if (t == null) return null;
        if (is(t, "java.util.UUID")) return "io.github.b077as.summer.core.Converters.UUID_VALUE";
        // a file path taken from a URL is a traversal bug waiting to happen
        if (is(t, "java.nio.file.Path")) return null;
        return writer.converter(t);
    }

    private boolean is(TypeMirror t, String name) { return t != null && graph.types.erasure(t).toString().equals(name); }

    private static TypeMirror argument(TypeMirror t) {
        return t instanceof DeclaredType d && d.getTypeArguments().size() == 1 ? d.getTypeArguments().getFirst() : null;
    }

    /** A {@code java.lang.reflect.Type} for the body, built from class literals. */
    private String typeExpression(TypeMirror t, VariableElement at) {
        if (t instanceof DeclaredType d && d.asElement() instanceof TypeElement e) {
            if (!graph.canSee(e)) graph.error(at, e.getQualifiedName() + " is not visible to the generated wiring: make it public");
            if (e.getKind() == ElementKind.INTERFACE && e.getQualifiedName().toString().startsWith(HTTP)) {
                graph.error(at, "cannot bind " + e.getSimpleName());
            }
            if (d.getTypeArguments().isEmpty()) return e.getQualifiedName() + ".class";
            StringJoiner args = new StringJoiner(", ", WEB + "Call.type(" + e.getQualifiedName() + ".class, ", ")");
            for (TypeMirror a : d.getTypeArguments()) args.add(typeExpression(a, at));
            return args.toString();
        }
        if (t.getKind() == TypeKind.ARRAY) return graph.types.erasure(t) + ".class";
        graph.error(at, "a body type cannot use wildcards or type variables");
        return "null";
    }

    /** Route annotations on a class that is not a controller would be silently ignored. */
    static List<ExecutableElement> routesOutsideControllers(TypeElement type) {
        List<ExecutableElement> out = new ArrayList<>();
        if (!isController(type)) {
            for (ExecutableElement m : ElementFilter.methodsIn(type.getEnclosedElements())) if (isRoute(m)) out.add(m);
        }
        return out;
    }
}
