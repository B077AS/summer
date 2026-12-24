package io.github.b077as.summer.processor;

import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.PrimitiveType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Function;
import java.util.regex.PatternSyntaxException;

/**
 * Writes the code that checks what clients send: a reference that is not {@code Optional} or {@code @Nullable} is
 * required, and the constraint annotations hold, all the way down through records, classes with getters, collections, maps
 * and arrays. A constraint that would not be checked does not compile.
 */
final class Validators {
    private static final List<String> CONSTRAINTS = List.of("Length", "Range", "Pattern", "Email");

    private final Graph graph;
    private final WiringWriter writer;
    private final Map<String, String> methods = new HashMap<>();
    private final StringBuilder pending = new StringBuilder();
    private final Map<String, String> forms = new HashMap<>();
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
     * The name of a generated method {@code (Call) -> Input<record>}, or null after reporting why the record cannot be read
     * from a form. {@code converter} gives the class that reads one scalar, or null.
     */
    String form(DeclaredType type, Element at, Function<TypeMirror, String> converter) {
        TypeElement record = (TypeElement) type.asElement();
        if (record.getKind() != ElementKind.RECORD || !type.getTypeArguments().isEmpty()) {
            graph.error(at, "Input<T> reads a form into a record that is not generic, not " + record.getSimpleName());
            return null;
        }
        String name = writer.type(type);
        String method = forms.get(name);
        if (method != null) return method;
        method = "form_" + forms.size();
        forms.put(name, method);
        if (!graph.canSee(record)) graph.error(at, record.getQualifiedName() + " is not visible to the generated wiring: make it public");

        StringBuilder read = new StringBuilder();
        StringBuilder checks = new StringBuilder();
        StringJoiner arguments = new StringJoiner(", ");
        for (RecordComponentElement c : record.getRecordComponents()) {
            TypeMirror t = c.asType();
            String field = c.getSimpleName().toString();
            String key = WiringWriter.quote(field);
            String local = "f" + ++variables;
            String raw = graph.types.erasure(t).toString();
            TypeMirror inner = t instanceof DeclaredType d && d.getTypeArguments().size() == 1 ? d.getTypeArguments().getFirst() : null;
            String value;
            if (t.getKind() == TypeKind.BOOLEAN) {
                value = "b.flag(" + key + ")";
            } else if (raw.equals("java.lang.String")) {
                value = "b.text(" + key + ")";
            } else if (raw.equals("java.util.Optional") && inner != null && is(inner, "java.lang.String")) {
                value = "java.util.Optional.ofNullable(b.text(" + key + ")).filter(s -> !s.isBlank())";
            } else if (raw.equals("java.util.Optional") && inner != null && converter.apply(inner) != null) {
                value = "java.util.Optional.ofNullable(b.one(" + key + ", " + converter.apply(inner) + ".parse()))";
            } else if (raw.equals("java.util.List") && inner != null && is(inner, "java.lang.String")) {
                value = "b.many(" + key + ", s -> s)";
            } else if (raw.equals("java.util.List") && inner != null && converter.apply(inner) != null) {
                value = "b.many(" + key + ", " + converter.apply(inner) + ".parse())";
            } else if (converter.apply(t) != null) {
                value = "b.one(" + key + ", " + converter.apply(t) + ".parse())";
            } else {
                graph.error(at, record.getSimpleName() + "." + field + " cannot be read from a form: use a String, number, boolean, "
                        + "enum, UUID or Duration, or an Optional or List of one");
                return null;
            }
            read.append("var ").append(local).append(" = ").append(value).append(";\n");
            boolean primitive = t.getKind().isPrimitive();
            if (primitive && t.getKind() != TypeKind.BOOLEAN) read.append("b.required(").append(key).append(", ").append(local).append(");\n");
            String lambda = lambda(t, at, field);
            if (lambda != null) {
                // a primitive is boxed here, and known to be there once ok()
                String boxed = primitive ? graph.types.boxedClass((PrimitiveType) t).getQualifiedName().toString() : writer.type(t);
                if (primitive) checks.append("if (").append(local).append(" != null) ");
                checks.append("b.<").append(boxed).append(">check(").append(key).append(", ").append(local).append(", ")
                        .append(lambda).append(");\n");
            }
            arguments.add(local);
        }
        pending.append("\n    private ").append(Routes.WEB).append("Input<").append(name).append("> ").append(method).append('(')
                .append(Routes.WEB).append("Call call) {\n        return call.input(b -> {\n").append(read).append(checks)
                .append("return b.ok() ? new ").append(name).append('(').append(arguments).append(") : null;\n        });\n    }\n");
        return method;
    }

    private boolean is(TypeMirror t, String name) { return graph.types.erasure(t).toString().equals(name); }

    /**
     * A lambda checking a value of type {@code t}, or null if nothing about it can be checked. {@code name} is the
     * field name errors are reported under, empty for a body.
     */
    String lambda(TypeMirror t, Element at, String name) {
        StringBuilder out = new StringBuilder();
        emit(out, "value_", t, t, WiringWriter.quote(name), name.isEmpty(), at);
        return out.isEmpty() ? null : "(value_, check_) -> {\n" + out + "}";
    }

    /** True if a constraint annotation appears on the type or inside its type arguments. */
    boolean constrained(TypeMirror t) {
        if (t.getAnnotationMirrors().stream().anyMatch(Validators::constraint)) return true;
        return switch (t) {
            case DeclaredType d -> d.getTypeArguments().stream().anyMatch(this::constrained);
            case ArrayType a -> constrained(a.getComponentType());
            case WildcardType w -> w.getExtendsBound() != null && constrained(w.getExtendsBound());
            default -> false;
        };
    }

    private static boolean constraint(AnnotationMirror m) { return CONSTRAINTS.stream().anyMatch(c -> is(m, c)); }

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

    /** What is said about a value where its type is written, as {@code T} perhaps, and where {@code T} was given. */
    private List<AnnotationMirror> annotations(TypeMirror t, TypeMirror written, Element at) {
        List<AnnotationMirror> all = new ArrayList<>(written.getAnnotationMirrors());
        for (AnnotationMirror m : t.getAnnotationMirrors()) {
            AnnotationMirror same = null;
            for (AnnotationMirror known : all) if (known.getAnnotationType().toString().equals(m.getAnnotationType().toString())) same = known;
            if (same == null) all.add(m);
            else if (constraint(m) && !same.toString().equals(m.toString())) {
                graph.error(at, "both " + same + " and " + m + " are said about one value: keep one");
            }
        }
        return all;
    }

    private static TypeMirror bound(TypeMirror t) { return t instanceof WildcardType w ? w.getExtendsBound() : t; }

    /** A type argument as it was written, if {@code written} is the same type as the one it is an argument of. */
    private static TypeMirror argument(TypeMirror written, int i, List<? extends TypeMirror> actual) {
        return written instanceof DeclaredType d && d.getTypeArguments().size() == actual.size() ? d.getTypeArguments().get(i) : actual.get(i);
    }

    /** {@code t} as the collection or map it is, so that a class of its own says what it holds. */
    private DeclaredType as(TypeMirror t, String wanted) {
        if (!(t instanceof DeclaredType d)) return null;
        if (graph.types.erasure(d).toString().equals(wanted)) return d;
        for (TypeMirror parent : graph.types.directSupertypes(d)) {
            if (!assignable(parent, wanted)) continue;
            DeclaredType found = as(parent, wanted);
            if (found != null) return found;
        }
        return null;
    }

    /**
     * @param t       the type with nothing left to fill in
     * @param written the same as the source has it, where the annotations are
     */
    private void emit(StringBuilder out, String value, TypeMirror t, TypeMirror written, String path, boolean top, Element at) {
        t = bound(t);
        written = bound(written);
        if (t == null || t.getKind() == TypeKind.TYPEVAR) return;
        if (written == null) written = t;
        List<AnnotationMirror> annotations = annotations(t, written, at);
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
            if (annotations.stream().anyMatch(Validators::constraint)) {
                graph.error(at, "a constraint on an Optional is about nothing: write it inside, as in Optional<@Length(max = 5) String>");
            }
            emit(inner, unwrapped, arguments.getFirst(), argument(written, 0, arguments), path, false, at);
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
        boolean array = t.getKind() == TypeKind.ARRAY;
        if (length != null && !text && !collection && !array) graph.error(at, "@Length applies to strings, collections and arrays, not " + graph.simple(t));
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
        if (length != null && (text || collection || array)) {
            String call = "check_.length(" + path + ", " + value + (array ? ".length" : "") + ", " + attribute(length, "min", 0) + ", "
                    + attribute(length, "max", Integer.MAX_VALUE) + ")";
            // a pattern is only run on a string of an acceptable length
            if (format.isEmpty()) inner.append(call).append(";\n");
            else inner.append("if (").append(call).append(") {\n").append(format).append("}\n");
        } else {
            inner.append(format);
        }
        if (range != null) range(inner, value, path, range);

        DeclaredType container = collection ? as(t, "java.util.Collection") : map ? as(t, "java.util.Map") : null;
        List<? extends TypeMirror> held = container == null ? List.of() : container.getTypeArguments();
        // List<@Length(max = 3) T> says it of T where it is written, and the type it is an argument of has as many
        TypeMirror source = arguments.size() == held.size() ? written : container;
        if (collection && held.size() == 1 || array) {
            String element = "v" + ++variables;
            String index = "i" + variables;
            StringBuilder each = new StringBuilder();
            TypeMirror one = array ? ((ArrayType) t).getComponentType() : held.getFirst();
            TypeMirror oneWritten = !array ? argument(source, 0, held) : written instanceof ArrayType a ? a.getComponentType() : one;
            emit(each, element, one, oneWritten, path + " + \"[\" + " + index + " + \"]\"", false, at);
            if (!each.isEmpty()) {
                inner.append("int ").append(index).append(" = 0;\nfor (var ").append(element).append(" : ").append(value).append(") {\n")
                        .append(each).append(index).append("++;\n}\n");
            }
        } else if (map && held.size() == 2) {
            if (constrained(held.get(0)) || constrained(argument(source, 0, held))) {
                String key = "v" + ++variables;
                StringBuilder keys = new StringBuilder();
                emit(keys, key, held.get(0), argument(source, 0, held), path, false, at);
                inner.append("for (var ").append(key).append(" : ").append(value).append(".keySet()) {\n").append(keys).append("}\n");
            }
            String element = "v" + ++variables;
            StringBuilder each = new StringBuilder();
            emit(each, element, held.get(1), argument(source, 1, held), path, false, at);
            if (!each.isEmpty()) inner.append("for (var ").append(element).append(" : ").append(value).append(".values()) {\n").append(each).append("}\n");
        } else if (!text && !collection && !map && !array && structured(t)) {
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
        String written = type + " " + t;   // with its annotations: Box<@Length(max = 3) String> is checked unlike Box<String>
        String known = methods.get(written);
        if (known != null) return known;
        String name = "check_" + methods.size();
        methods.put(written, name);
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
                TypeMirror actual = graph.types.asMemberOf(t, field);
                String value = "v" + ++variables;
                String path = "(path_.isEmpty() ? \"" + field.getSimpleName() + "\" : path_ + \"." + field.getSimpleName() + "\")";
                StringBuilder check = new StringBuilder();
                // the one has the type variables filled in, the other the annotations
                emit(check, value, actual, declared, path, false, at);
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
