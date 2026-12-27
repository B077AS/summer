package io.github.b077as.summer.processor;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.PrimitiveType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * How a value of the application's own type gets into a column: {@code @As} or {@code @Json}, on the member or on the type.
 *
 * @param column the type the column is read as; null for JSON
 * @param problem what is wrong with it, or null
 */
record Conversion(String type, String made, TypeMirror column, String problem) {
    static final String AS = Rows.PACKAGE + "As";
    static final String JSON = Rows.PACKAGE + "Json";
    private static final String COLUMN_TYPE = Rows.PACKAGE + "ColumnType";
    private static final String MODEL = Rows.PACKAGE + "Model";

    /** The {@code static final} fields of a generated class that hold its conversions. */
    static final class Constants {
        private final Map<Conversion, String> names = new LinkedHashMap<>();

        String of(Conversion c) { return names.computeIfAbsent(c, x -> "AS_" + names.size()); }

        String write() {
            StringBuilder out = new StringBuilder();
            names.forEach((c, name) -> out.append("    private static final ").append(c.type()).append(' ').append(name).append(" = ").append(c.made()).append(";\n"));
            return out.isEmpty() ? "" : out.append('\n').toString();
        }

        String read(Conversion c, String raw) { return c == null ? raw : MODEL + ".read(" + of(c) + ", " + raw + ")"; }

        String write(Conversion c, String value) { return c == null ? value : MODEL + ".write(" + of(c) + ", " + value + ")"; }

        String writeOptional(Conversion c, String value) { return MODEL + ".writeOptional(" + of(c) + ", " + value + ")"; }

        String writeAll(Conversion c, String value) { return MODEL + ".writeAll(" + of(c) + ", " + value + ")"; }
    }

    boolean json() { return column == null; }

    private static Conversion bad(String problem) { return new Conversion("", "", null, problem); }

    /** Null if {@code type} is a column by itself. {@code member} may be null: then only what the type says counts. */
    static Conversion of(ProcessingEnvironment env, Element member, TypeMirror type) {
        TypeMirror boxed = type instanceof PrimitiveType p ? env.getTypeUtils().boxedClass(p).asType() : type;
        TypeElement element = boxed instanceof DeclaredType d && d.asElement() instanceof TypeElement e ? e : null;
        for (Element at : new Element[] {member, element}) {
            if (at == null) continue;
            AnnotationMirror as = Annotations.find(at, AS);
            boolean json = Annotations.has(at, JSON);
            if ((as != null || json) && hidden(boxed) != null) return bad("names " + hidden(boxed) + ", which is private: the code that reads it could not see it");
            if (as != null && json) return bad("is @Json or @As, not both");
            if (json) return json(env, boxed);
            if (as != null) return as(env, boxed, Annotations.value(as, "value"));
        }
        return null;
    }

    private static Conversion json(ProcessingEnvironment env, TypeMirror type) {
        if (env.getElementUtils().getTypeElement("io.github.b077as.json.Json77") == null) {
            return bad("is @Json, which needs json77 among the application's dependencies (summer-web brings it)");
        }
        String related = related(type);
        if (related != null) return bad("is @Json of " + related + ", whose relations would not come back: keep a record of its own");
        String token = token(type);
        if (token == null) return bad("is @Json of a type that says too little: write out " + type + " without ? and type variables");
        return new Conversion(COLUMN_TYPE + "<" + name(type) + ", " + MODEL + ".JsonText>",
                "new " + Rows.PACKAGE + "JsonColumn<>(" + token + ")", null, null);
    }

    private static Conversion as(ProcessingEnvironment env, TypeMirror type, Object value) {
        if (!(value instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement converter)) return bad("names a class that does not exist");
        String name = converter.getQualifiedName().toString();
        boolean made = converter.getKind() == ElementKind.CLASS && !converter.getModifiers().contains(Modifier.ABSTRACT) && converter.getTypeParameters().isEmpty();
        for (Element e = converter; e instanceof TypeElement t; e = e.getEnclosingElement()) {
            if (t.getEnclosingElement() instanceof TypeElement && !t.getModifiers().contains(Modifier.STATIC) && !t.getEnclosingElement().getKind().isInterface()
                    || !t.getModifiers().contains(Modifier.PUBLIC)) made = false;
        }
        boolean constructor = false;
        for (ExecutableElement c : ElementFilter.constructorsIn(converter.getEnclosedElements())) {
            constructor |= c.getParameters().isEmpty() && c.getModifiers().contains(Modifier.PUBLIC)
                    && c.getThrownTypes().stream().allMatch(t -> unchecked(env, t));
        }
        if (!made || !constructor) return bad("is kept by " + name + ", which has to be a public class with a public constructor without arguments (or checked exceptions)");
        DeclaredType shape = shape(env, d);
        if (shape == null || shape.getTypeArguments().size() != 2) return bad("is kept by " + name + ", which does not say its types: implements ColumnType<" + name(type) + ", String>");
        TypeMirror from = shape.getTypeArguments().getFirst();
        TypeMirror column = shape.getTypeArguments().getLast();
        if (!env.getTypeUtils().isSameType(from, type) && !name(from).equals(name(type))) return bad("is a " + name(type) + ", and " + name + " keeps a " + name(from));
        return new Conversion(COLUMN_TYPE + "<" + name(from) + ", " + name(column) + ">", "new " + name + "()", column, null);
    }

    private static boolean unchecked(ProcessingEnvironment env, TypeMirror thrown) {
        return List.of("java.lang.RuntimeException", "java.lang.Error").stream()
                .anyMatch(name -> env.getTypeUtils().isSubtype(thrown, env.getElementUtils().getTypeElement(name).asType()));
    }

    /** The first type in this one that generated code could not name, or null. */
    static String hidden(TypeMirror t) {
        if (t instanceof ArrayType a) return hidden(a.getComponentType());
        if (t instanceof WildcardType w) return w.getExtendsBound() != null ? hidden(w.getExtendsBound()) : w.getSuperBound() != null ? hidden(w.getSuperBound()) : null;
        if (!(t instanceof DeclaredType d)) return null;
        for (Element e = d.asElement(); e instanceof TypeElement; e = e.getEnclosingElement()) {
            if (e.getModifiers().contains(Modifier.PRIVATE)) return e.getSimpleName().toString();
        }
        for (TypeMirror a : d.getTypeArguments()) {
            String found = hidden(a);
            if (found != null) return found;
        }
        return null;
    }

    /** The first entity with relations in this type, or null: what a relation held does not come back from JSON. */
    private static String related(TypeMirror t) {
        if (t instanceof ArrayType a) return related(a.getComponentType());
        if (!(t instanceof DeclaredType d)) return null;
        if (Annotations.has(d.asElement(), Entities.TABLE)) {
            for (Element e : d.asElement().getEnclosedElements()) {
                if (e.getKind() == ElementKind.FIELD && Annotations.has(e, Rows.PACKAGE + "Link")) return d.asElement().getSimpleName().toString();
            }
        }
        for (TypeMirror a : d.getTypeArguments()) {
            String found = related(a);
            if (found != null) return found;
        }
        return null;
    }

    private static DeclaredType shape(ProcessingEnvironment env, TypeMirror t) {
        if (t instanceof DeclaredType d && ((TypeElement) d.asElement()).getQualifiedName().contentEquals(COLUMN_TYPE)) return d;
        for (TypeMirror parent : env.getTypeUtils().directSupertypes(t)) {
            DeclaredType found = shape(env, parent);
            if (found != null) return found;
        }
        return null;
    }

    /** The type as generated code writes it, without the annotations its uses can carry. */
    static String name(TypeMirror t) {
        if (t instanceof DeclaredType d && d.asElement() instanceof TypeElement e) {
            if (d.getTypeArguments().isEmpty()) return e.getQualifiedName().toString();
            StringJoiner arguments = new StringJoiner(", ", "<", ">");
            d.getTypeArguments().forEach(a -> arguments.add(name(a)));
            return e.getQualifiedName() + arguments.toString();
        }
        if (t instanceof ArrayType a) return name(a.getComponentType()) + "[]";
        if (t instanceof WildcardType w) {
            return w.getSuperBound() != null ? "? super " + name(w.getSuperBound()) : w.getExtendsBound() != null ? "? extends " + name(w.getExtendsBound()) : "?";
        }
        return t.getKind().name().toLowerCase(java.util.Locale.ROOT);
    }

    /** The type as a {@code java.lang.reflect.Type} at run time, or null. */
    private static String token(TypeMirror t) { return token(t, Rows.PACKAGE + "JsonColumn.type(", ")"); }

    /** Between {@code open} and {@code close}: what makes the type out of a class and its arguments. */
    static String token(TypeMirror t, String open, String close) {
        if (t.getKind().isPrimitive()) return name(t) + ".class";
        if (t instanceof ArrayType a) {
            TypeMirror inner = a.getComponentType();
            return inner instanceof DeclaredType d && !d.getTypeArguments().isEmpty() || inner.getKind() == TypeKind.TYPEVAR ? null : name(t) + ".class";
        }
        if (!(t instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement e)) return null;
        if (e.getTypeParameters().size() != d.getTypeArguments().size()) return null;       // raw
        if (d.getTypeArguments().isEmpty()) return e.getQualifiedName() + ".class";
        StringJoiner arguments = new StringJoiner(", ", open, close);
        arguments.add(e.getQualifiedName() + ".class");
        for (TypeMirror a : d.getTypeArguments()) {
            String token = token(a, open, close);
            if (token == null) return null;
            arguments.add(token);
        }
        return arguments.toString();
    }

    /** {@code Conversion}s are the same if they say the same: type mirrors do not compare. */
    @Override public boolean equals(Object o) { return o instanceof Conversion c && c.type.equals(type) && c.made.equals(made); }

    @Override public int hashCode() { return made.hashCode(); }
}
