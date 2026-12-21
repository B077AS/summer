package io.github.b077as.summer.processor;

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
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.PatternSyntaxException;

/**
 * Writes the code that checks what clients send: a reference that is not {@code Optional} or {@code @Nullable} is
 * required, and the constraint annotations hold, all the way down through records, classes with getters and collections.
 */
final class Validators {
    private static final List<String> CONSTRAINTS = List.of("Length", "Range", "Pattern", "Email");

    private final Graph graph;
    private final WiringWriter writer;
    private final Map<String, String> methods = new HashMap<>();
    private final StringBuilder pending = new StringBuilder();
    private int variables;

    Validators(Graph graph, WiringWriter writer) {
        this.graph = graph;
        this.writer = writer;
    }

    /** The methods written since the last call. */
    String take() {
        String out = pending.toString();
        pending.setLength(0);
        return out;
    }

    /**
     * A lambda checking a value of type {@code t}, or null if nothing about it can be checked. {@code name} is the
     * field name errors are reported under, empty for a body.
     */
    String lambda(TypeMirror t, Element at, String name) {
        StringBuilder out = new StringBuilder();
        emit(out, "value_", t, t.getAnnotationMirrors(), WiringWriter.quote(name), name.isEmpty(), at);
        return out.isEmpty() ? null : "(value_, check_) -> {\n" + out + "}";
    }

    /** True if a constraint annotation appears on the type or inside its type arguments. */
    boolean constrained(TypeMirror t) {
        if (t.getAnnotationMirrors().stream().anyMatch(m -> CONSTRAINTS.stream().anyMatch(c -> is(m, c)))) return true;
        return t instanceof DeclaredType d && d.getTypeArguments().stream().anyMatch(this::constrained);
    }

    private static boolean is(AnnotationMirror m, String simpleName) {
        return ((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(Routes.WEB + simpleName);
    }

    private static AnnotationMirror find(List<? extends AnnotationMirror> annotations, String simpleName) {
        for (AnnotationMirror m : annotations) if (is(m, simpleName)) return m;
        return null;
    }

    private static Object attribute(AnnotationMirror m, String name, Object otherwise) {
        for (var e : m.getElementValues().entrySet()) if (e.getKey().getSimpleName().contentEquals(name)) return e.getValue().getValue();
        return otherwise;
    }

    private static boolean nullable(List<? extends AnnotationMirror> annotations) {
        return annotations.stream().anyMatch(m -> m.getAnnotationType().asElement().getSimpleName().contentEquals("Nullable"));
    }

    private boolean assignable(TypeMirror t, String to) {
        TypeElement wanted = graph.elements.getTypeElement(to);
        return wanted != null && graph.types.isAssignable(graph.types.erasure(t), graph.types.erasure(wanted.asType()));
    }

    private void emit(StringBuilder out, String value, TypeMirror t, List<? extends AnnotationMirror> annotations, String path,
                      boolean top, Element at) {
        if (t instanceof WildcardType w) t = w.getExtendsBound();
        if (t == null || t.getKind() == TypeKind.TYPEVAR) return;
        AnnotationMirror length = find(annotations, "Length");
        AnnotationMirror range = find(annotations, "Range");
        AnnotationMirror pattern = find(annotations, "Pattern");
        AnnotationMirror email = find(annotations, "Email");

        if (t.getKind().isPrimitive()) {
            if (length != null || pattern != null || email != null) graph.error(at, "@Length, @Pattern and @Email do not apply to " + t.getKind());
            if (range != null) range(out, value, path, range);
            return;
        }
        String raw = graph.types.erasure(t).toString();
        List<? extends TypeMirror> arguments = t instanceof DeclaredType d ? d.getTypeArguments() : List.of();
        if (raw.equals("java.util.Optional") && arguments.size() == 1) {
            StringBuilder inner = new StringBuilder();
            String unwrapped = "v" + ++variables;
            emit(inner, unwrapped, arguments.getFirst(), arguments.getFirst().getAnnotationMirrors(), path, false, at);
            if (!inner.isEmpty()) {
                out.append("if (").append(value).append(" != null && ").append(value).append(".isPresent()) {\nvar ").append(unwrapped)
                        .append(" = ").append(value).append(".get();\n").append(inner).append("}\n");
            }
            return;
        }

        StringBuilder inner = new StringBuilder();
        boolean text = assignable(t, "java.lang.CharSequence");
        boolean collection = assignable(t, "java.util.Collection");
        boolean map = assignable(t, "java.util.Map");
        if (length != null && !text && !collection) graph.error(at, "@Length applies to strings and collections, not " + graph.simple(t));
        if ((pattern != null || email != null) && !text) graph.error(at, "@Pattern and @Email apply to strings, not " + graph.simple(t));
        if (range != null && !assignable(t, "java.lang.Number")) graph.error(at, "@Range applies to numbers, not " + graph.simple(t));

        StringBuilder format = new StringBuilder();
        if (pattern != null) {
            String regex = String.valueOf(attribute(pattern, "value", ""));
            try {
                java.util.regex.Pattern.compile(regex);
            } catch (PatternSyntaxException e) {
                graph.error(at, "@Pattern: " + e.getDescription());
            }
            format.append("check_.pattern(").append(path).append(", ").append(value).append(", ").append(WiringWriter.quote(regex)).append(");\n");
        }
        if (email != null) format.append("check_.email(").append(path).append(", ").append(value).append(");\n");
        if (length != null && (text || collection)) {
            String call = "check_.length(" + path + ", " + value + ", " + attribute(length, "min", 0) + ", "
                    + attribute(length, "max", Integer.MAX_VALUE) + ")";
            // a pattern is only run on a string of an acceptable length
            if (format.isEmpty()) inner.append(call).append(";\n");
            else inner.append("if (").append(call).append(") {\n").append(format).append("}\n");
        } else {
            inner.append(format);
        }
        if (range != null) range(inner, value, path, range);

        if (collection && arguments.size() == 1) {
            String element = "v" + ++variables;
            String index = "i" + variables;
            StringBuilder each = new StringBuilder();
            emit(each, element, arguments.getFirst(), arguments.getFirst().getAnnotationMirrors(), path + " + \"[\" + " + index + " + \"]\"", false, at);
            if (!each.isEmpty()) {
                inner.append("int ").append(index).append(" = 0;\nfor (var ").append(element).append(" : ").append(value).append(") {\n")
                        .append(each).append(index).append("++;\n}\n");
            }
        } else if (map && arguments.size() == 2) {
            String element = "v" + ++variables;
            StringBuilder each = new StringBuilder();
            emit(each, element, arguments.get(1), arguments.get(1).getAnnotationMirrors(), path, false, at);
            if (!each.isEmpty()) inner.append("for (var ").append(element).append(" : ").append(value).append(".values()) {\n").append(each).append("}\n");
        } else if (!text && !collection && !map && structured(t)) {
            inner.append(method((DeclaredType) t, at)).append('(').append(value).append(", ").append(path).append(", check_);\n");
        }

        if (top && inner.isEmpty()) return;
        if (nullable(annotations)) {
            if (!inner.isEmpty()) out.append("if (").append(value).append(" != null) {\n").append(inner).append("}\n");
        } else if (inner.isEmpty()) {
            // the field name is only put together for a failure
            out.append("if (").append(value).append(" == null) check_.required(").append(path).append(", null);\n");
        } else {
            out.append("if (").append(value).append(" != null) {\n").append(inner).append("} else check_.required(").append(path).append(", null);\n");
        }
    }

    private static void range(StringBuilder out, String value, String path, AnnotationMirror range) {
        out.append("check_.range(").append(path).append(", ").append(value).append(", ").append(attribute(range, "min", Long.MIN_VALUE))
                .append("L, ").append(attribute(range, "max", Long.MAX_VALUE)).append("L);\n");
    }

    private boolean structured(TypeMirror t) {
        if (!(t instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement e)) return false;
        String name = e.getQualifiedName().toString();
        return (e.getKind() == ElementKind.RECORD || e.getKind() == ElementKind.CLASS)
                && !name.startsWith("java.") && !name.startsWith("javax.") && !name.startsWith(Routes.HTTP);
    }

    /** The validator of one record or class; written once, so that a type may contain itself. */
    private String method(DeclaredType t, Element at) {
        String type = writer.type(t);
        String known = methods.get(type);
        if (known != null) return known;
        String name = "check_" + methods.size();
        methods.put(type, name);
        TypeElement e = (TypeElement) t.asElement();
        if (!graph.canSee(e)) graph.error(at, e.getQualifiedName() + " is not visible to the generated wiring: make it public");
        StringBuilder body = new StringBuilder();
        for (TypeElement c = e; c != null && !c.getQualifiedName().toString().startsWith("java."); c = parent(c)) {
            for (VariableElement field : ElementFilter.fieldsIn(c.getEnclosedElements())) {
                if (field.getModifiers().contains(Modifier.STATIC) || field.getModifiers().contains(Modifier.TRANSIENT)) continue;
                ExecutableElement accessor = accessor(c, field);
                TypeMirror declared = field.asType();
                if (accessor == null) {
                    if (constrained(declared)) graph.error(at, c.getSimpleName() + "." + field.getSimpleName() + " has a constraint but no getter");
                    continue;
                }
                TypeMirror actual = c.equals(e) ? graph.types.asMemberOf(t, field) : declared;
                String value = "v" + ++variables;
                String path = "(path_.isEmpty() ? \"" + field.getSimpleName() + "\" : path_ + \"." + field.getSimpleName() + "\")";
                StringBuilder check = new StringBuilder();
                // asMemberOf resolves type variables but may lose the annotations, which the declaration has
                emit(check, value, declared.getKind() == TypeKind.TYPEVAR ? actual : declared, declared.getAnnotationMirrors(), path, false, at);
                if (!check.isEmpty()) {
                    body.append("{\nvar ").append(value).append(" = value_.").append(accessor.getSimpleName()).append("();\n")
                            .append(check).append("}\n");
                }
            }
        }
        pending.append("\n    private void ").append(name).append('(').append(type).append(" value_, String path_, ")
                .append(Routes.WEB).append("Check check_) {\n").append(body).append("    }\n");
        return name;
    }

    private static TypeElement parent(TypeElement t) {
        return t.getSuperclass() instanceof DeclaredType d && d.asElement() instanceof TypeElement e ? e : null;
    }

    private ExecutableElement accessor(TypeElement owner, VariableElement field) {
        String name = field.getSimpleName().toString();
        String capital = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        List<String> wanted = owner.getKind() == ElementKind.RECORD ? List.of(name)
                : List.of("get" + capital, "is" + capital, name.startsWith("is") ? name : "is" + capital);
        for (ExecutableElement m : ElementFilter.methodsIn(owner.getEnclosedElements())) {
            if (!m.getParameters().isEmpty() || m.getModifiers().contains(Modifier.STATIC) || !wanted.contains(m.getSimpleName().toString())) continue;
            if (m.getModifiers().contains(Modifier.PUBLIC) || !m.getModifiers().contains(Modifier.PRIVATE) && graph.samePackage(m)) return m;
        }
        return null;
    }
}
