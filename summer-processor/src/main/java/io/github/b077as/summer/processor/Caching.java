package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Converters;
import io.github.b077as.summer.core.Forgets;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.PrimitiveType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

/** {@code @Cached} and {@code @Forgets}: what they mean, and what is wrong with them. */
final class Caching {
    private static final String JSON = "io.github.b077as.json.";

    /**
     * A {@code @Cached} method.
     *
     * @param kept    what it returns, without the {@code Optional} around it
     * @param token   the same as a {@code java.lang.reflect.Type}, or null if there is no JSON for it
     * @param shape   changes when the fields of the type do
     * @param problem why it would not come back from JSON as it was, or null
     */
    record Cached(ExecutableElement method, String field, String name, long nanos, int max, TypeMirror returns, TypeMirror kept, boolean optional,
                  String token, String shape, String problem) { }

    /** @param arguments the expressions that make the key, or null to forget all; {@code unless} is a condition under which there is none */
    record Forgotten(Cached cached, String arguments, String unless) { }

    private Caching() { }

    private static List<ExecutableElement> methods(ProcessingEnvironment env, TypeElement type) { return ElementFilter.methodsIn(env.getElementUtils().getAllMembers(type)); }

    private static boolean cached(Element m) { return m.getAnnotation(io.github.b077as.summer.core.Cached.class) != null; }

    static boolean used(ProcessingEnvironment env, TypeElement type) {
        return methods(env, type).stream().anyMatch(m -> cached(m) || m.getAnnotationsByType(Forgets.class).length > 0);
    }

    static void find(Graph graph, Node b, TypeElement t) {
        if (!used(graph.env, t)) return;
        List<ExecutableElement> all = methods(graph.env, t);
        if (t.getKind() != ElementKind.CLASS || t.getModifiers().contains(Modifier.FINAL)) {
            graph.error(t, "a class with @Cached or @Forgets methods cannot be final or a record: a subclass acts on them");
            return;
        }
        if (b.scope != Node.Scope.SINGLETON && all.stream().anyMatch(Caching::cached)) {
            graph.error(t, "a component with @Cached methods is a singleton: what they return is kept for everybody");
        }
        for (ExecutableElement m : all) if (cached(m) && overridable(graph, m, t, "@Cached")) cached(graph, b, t, m);
        for (ExecutableElement m : all) {
            Forgets[] forgets = m.getAnnotationsByType(Forgets.class);
            if (forgets.length == 0 || !overridable(graph, m, t, "@Forgets")) continue;
            List<Forgotten> out = new ArrayList<>();
            for (Forgets each : forgets) forgets(graph, b, t, m, each, out);
            b.forgetting.put(m, out);
        }
    }

    private static boolean overridable(Graph graph, ExecutableElement m, TypeElement t, String what) {
        var modifiers = m.getModifiers();
        var packages = graph.env.getElementUtils();
        String problem = modifiers.contains(Modifier.FINAL) || modifiers.contains(Modifier.STATIC) || modifiers.contains(Modifier.PRIVATE)
                ? "cannot be private, static or final: a subclass overrides it"
                : !m.getTypeParameters().isEmpty() ? "cannot be generic"
                : !modifiers.contains(Modifier.PUBLIC) && !packages.getPackageOf(m).equals(packages.getPackageOf(t)) ? "inherited from another package must be public"
                : m.getThrownTypes().stream().anyMatch(x -> x.toString().equals("java.lang.Throwable")) ? "cannot throw Throwable" : null;
        if (problem != null) graph.error(m, "a " + what + " method " + problem);
        return problem == null;
    }

    private static void cached(Graph graph, Node b, TypeElement t, ExecutableElement m) {
        var annotation = m.getAnnotation(io.github.b077as.summer.core.Cached.class);
        ExecutableType as = (ExecutableType) graph.env.getTypeUtils().asMemberOf((DeclaredType) t.asType(), m);
        String name = m.getSimpleName().toString();
        if (as.getReturnType().getKind() == TypeKind.VOID) {
            graph.error(m, "@Cached keeps what a method returns, and " + name + " returns nothing");
            return;
        }
        if (Annotations.has(m, Subclass.TX)) graph.error(m, "a method is @Cached or @Tx, not both: let the @Cached one call the @Tx one");
        if (m.getAnnotationsByType(Forgets.class).length > 0) graph.error(m, "a method is @Cached or @Forgets, not both");
        long nanos = 0;
        try {
            Duration time = Converters.DURATION.parse().apply(annotation.value());
            if (time.toMillis() > 0 && time.toDays() <= 3650) nanos = time.toNanos();
        } catch (RuntimeException notOne) {
            // said below
        }
        if (nanos == 0) graph.error(m, "@Cached: '" + annotation.value() + "' is not how long to keep it: " + Converters.DURATION.expected() + ", from a millisecond to ten years");
        if (annotation.max() < 1) graph.error(m, "@Cached(max): at least 1");
        for (int i = 0; i < m.getParameters().size(); i++) {
            TypeMirror p = as.getParameterTypes().get(i);
            if (!key(graph, p)) {
                graph.error(m.getParameters().get(i), "a @Cached method can have parameters that are texts, numbers, booleans, enums, UUIDs, dates and times, and lists of them. "
                        + "Of " + Conversion.name(p) + ", take the parts that the result depends on");
            }
        }
        if (b.cached.containsKey(name)) {
            graph.error(m, "two @Cached methods are called " + name + ": give them different names");
            return;
        }
        TypeMirror returns = as.getReturnType() instanceof PrimitiveType p ? graph.env.getTypeUtils().boxedClass(p).asType() : as.getReturnType();
        boolean optional = returns instanceof DeclaredType d && d.asElement().toString().equals("java.util.Optional") && !d.getTypeArguments().isEmpty();
        TypeMirror kept = optional ? ((DeclaredType) returns).getTypeArguments().getFirst() : returns;
        String token = null;
        Shape shape = new Shape(graph.env);
        shape.add(kept);
        if (graph.env.getElementUtils().getTypeElement(JSON + "Json77") != null) token = Conversion.token(kept, JSON + "TypeRef.of(", ").type()");
        if (shape.problem == null && Conversion.hidden(kept) != null) shape.problem = Conversion.hidden(kept) + " is private";
        if (shape.problem == null && token == null) shape.problem = "JSON cannot be written for " + Conversion.name(kept);
        String field = "cache" + b.cached.size();
        b.cached.put(name, new Cached(m, field, t.getQualifiedName() + "." + name, nanos, annotation.max(), returns, kept, optional, token, shape.hash(), shape.problem));
    }

    /** Whether the same values always make the same text, and others another one. */
    private static boolean key(Graph graph, TypeMirror t) {
        if (t.getKind().isPrimitive()) return true;
        if (!(t instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement e)) return false;
        if (e.getKind() == ElementKind.ENUM) return true;
        String name = e.getQualifiedName().toString();
        if (Set.of("java.util.List", "java.util.Optional").contains(name)) return d.getTypeArguments().size() == 1 && key(graph, d.getTypeArguments().getFirst());
        if (Set.of("java.lang.String", "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Double", "java.lang.Float", "java.lang.Boolean",
                "java.lang.Character", "java.util.UUID", "java.math.BigDecimal", "java.math.BigInteger", "java.time.Duration", "java.time.Period", "java.time.ZoneId").contains(name)) return true;
        TypeElement date = graph.env.getElementUtils().getTypeElement("java.time.temporal.TemporalAccessor");
        return name.startsWith("java.time.") && e.getKind() == ElementKind.CLASS && graph.env.getTypeUtils().isSubtype(t, date.asType());
    }

    private static void forgets(Graph graph, Node b, TypeElement t, ExecutableElement m, Forgets forgets, List<Forgotten> out) {
        if (forgets.value().length == 0) graph.error(m, "@Forgets names no @Cached method");
        for (String name : forgets.value()) {
            Cached cached = b.cached.get(name);
            if (cached == null) {
                if (methods(graph.env, t).stream().noneMatch(x -> cached(x) && x.getSimpleName().contentEquals(name))) {     // else it has an error of its own
                    graph.error(m, "@Forgets: " + t.getSimpleName() + " has no @Cached method called " + name
                            + (b.cached.isEmpty() ? "" : ". It has " + String.join(", ", b.cached.keySet())));
                }
                continue;
            }
            if (forgets.all()) {
                out.add(new Forgotten(cached, null, null));
                continue;
            }
            StringJoiner arguments = new StringJoiner(", ");
            Set<String> unless = new java.util.LinkedHashSet<>();
            boolean good = true;
            ExecutableType wanted = (ExecutableType) graph.env.getTypeUtils().asMemberOf((DeclaredType) t.asType(), cached.method);
            for (int i = 0; i < cached.method.getParameters().size(); i++) {
                String found = argument(graph, t, m, name, cached.method.getParameters().get(i).getSimpleName().toString(), wanted.getParameterTypes().get(i), unless);
                good &= found != null;
                arguments.add(String.valueOf(found));
            }
            if (good) out.add(new Forgotten(cached, arguments.toString(), unless.isEmpty() ? null : String.join(" || ", unless)));
        }
    }

    /** What gives the value of the cached method's parameter, in terms of the parameters of this one. */
    private static String argument(Graph graph, TypeElement t, ExecutableElement m, String cached, String name, TypeMirror type, Set<String> unless) {
        ExecutableType as = (ExecutableType) graph.env.getTypeUtils().asMemberOf((DeclaredType) t.asType(), m);
        List<String> found = new ArrayList<>();
        List<String> within = new ArrayList<>();
        for (int i = 0; i < m.getParameters().size(); i++) {
            VariableElement p = m.getParameters().get(i);
            TypeMirror own = as.getParameterTypes().get(i);
            if (p.getSimpleName().contentEquals(name)) {
                if (same(graph, own, type)) return name;
                graph.error(m, "@Forgets: " + name + " is " + Conversion.name(own) + " here and " + Conversion.name(type) + " in " + cached + ", so it would forget nothing");
                return null;
            }
            String getter = getter(graph, own, name, type);
            if (getter == null) continue;
            found.add(p.getSimpleName() + "." + getter + "()");
            within.add(p.getSimpleName() + " == null");
        }
        if (found.size() == 1) {
            unless.add(within.getFirst());
            return found.getFirst();
        }
        graph.error(m, "@Forgets: " + cached + " is kept by its " + name + (found.isEmpty() ? ", and this method has no parameter of that name, nor one with it inside. Use all = true to forget all of them"
                : ", which could be " + String.join(" or ", found) + ": add a parameter called " + name));
        return null;
    }

    /** {@code id}, {@code getId} or {@code isId} of an own type, if it gives the same type. */
    private static String getter(Graph graph, TypeMirror owner, String name, TypeMirror type) {
        if (!(owner instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement e) || e.getQualifiedName().toString().startsWith("java.")) return null;
        String capital = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (String candidate : List.of(name, "get" + capital, "is" + capital)) {
            for (ExecutableElement g : methods(graph.env, e)) {
                if (!g.getSimpleName().contentEquals(candidate) || !g.getParameters().isEmpty() || g.getModifiers().contains(Modifier.STATIC) || !g.getThrownTypes().isEmpty()) continue;
                boolean visible = g.getModifiers().contains(Modifier.PUBLIC) || e.getKind().isInterface()
                        || !g.getModifiers().contains(Modifier.PRIVATE) && graph.env.getElementUtils().getPackageOf(g).equals(graph.env.getElementUtils().getPackageOf(graph.app));
                if (visible && same(graph, ((ExecutableType) graph.env.getTypeUtils().asMemberOf(d, g)).getReturnType(), type)) return candidate;
            }
        }
        return null;
    }

    private static boolean same(Graph graph, TypeMirror a, TypeMirror b) { return boxed(graph, a).equals(boxed(graph, b)); }

    private static String boxed(Graph graph, TypeMirror t) { return Conversion.name(t instanceof PrimitiveType p ? graph.env.getTypeUtils().boxedClass(p).asType() : t); }

    /** All that JSON of a type depends on, and whether it would come back as it was. */
    private static final class Shape {
        private final ProcessingEnvironment env;
        private final StringBuilder text = new StringBuilder();
        private final Set<String> seen = new HashSet<>();
        String problem;

        Shape(ProcessingEnvironment env) { this.env = env; }

        private void problem(String what) { if (problem == null) problem = what; }

        void add(TypeMirror t) {
            if (t.getKind().isPrimitive()) {
                text.append(Conversion.name(t)).append(';');
                return;
            }
            if (t instanceof ArrayType a) {
                text.append('[');
                add(a.getComponentType());
                return;
            }
            if (!(t instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement e)) {
                problem(t + " says too little");
                return;
            }
            String name = e.getQualifiedName().toString();
            text.append(name).append('(');
            if (!e.getTypeParameters().isEmpty() && d.getTypeArguments().isEmpty()) problem(name + " does not say of what");
            d.getTypeArguments().forEach(this::add);
            text.append(')');
            if (name.startsWith("java.")) {
                if (!plain(e, name)) problem("a " + name + " says too little");
                return;
            }
            if (!seen.add(Conversion.name(t))) return;
            if (e.getKind() == ElementKind.ENUM) {
                for (Element c : e.getEnclosedElements()) if (c.getKind() == ElementKind.ENUM_CONSTANT) text.append(c.getSimpleName()).append(',');
                return;
            }
            if (e.getModifiers().contains(Modifier.ABSTRACT)) {
                if (e.getPermittedSubclasses().isEmpty() && !Annotations.has(e, JSON + "annotation.JsonSubTypes")) problem(e.getSimpleName() + " does not say which class it was");
                for (TypeMirror permitted : e.getPermittedSubclasses()) if (permitted instanceof DeclaredType p && ((TypeElement) p.asElement()).getTypeParameters().isEmpty()) add(permitted);
            }
            fields(d, e);
        }

        private boolean plain(TypeElement e, String name) {
            return e.getKind() == ElementKind.ENUM || name.startsWith("java.time.") || PLAIN.contains(name);
        }

        /** What {@code @JsonIgnore} says on what a method implements counts too. */
        private void left(TypeElement type, TypeMirror from) {
            if (!(from instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement e) || e.getQualifiedName().contentEquals("java.lang.Object")) return;
            for (Element m : e.getEnclosedElements()) {
                for (String hidden : List.of("JsonIgnore", "JsonSecret")) {
                    if (Annotations.has(m, JSON + "annotation." + hidden)) problem(type.getSimpleName() + "." + m.getSimpleName() + " is @" + hidden);
                }
            }
            for (TypeMirror parent : env.getTypeUtils().directSupertypes(from)) left(type, parent);
        }

        private static final Set<String> PLAIN = Set.of("java.lang.String", "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Double",
                "java.lang.Float", "java.lang.Boolean", "java.lang.Character", "java.math.BigDecimal", "java.math.BigInteger", "java.util.UUID", "java.util.Date",
                "java.util.Optional", "java.util.List", "java.util.Set", "java.util.Map", "java.util.Collection");

        /** Whether anything outside of the class can read the field. */
        private boolean readable(TypeElement e, Element field) {
            if (field.getModifiers().contains(Modifier.PUBLIC) || e.getKind() == ElementKind.RECORD) return true;
            String name = field.getSimpleName().toString();
            String capital = Character.toUpperCase(name.charAt(0)) + name.substring(1);
            return methods(env, e).stream().anyMatch(m -> m.getParameters().isEmpty() && m.getModifiers().contains(Modifier.PUBLIC)
                    && List.of("get" + capital, "is" + capital, name.startsWith("is") ? name : "is" + capital).contains(m.getSimpleName().toString()));
        }

        private void fields(DeclaredType d, TypeElement e) {
            boolean links = Annotations.has(e, Entities.TABLE);
            left(e, d);
            for (Element m : env.getElementUtils().getAllMembers(e)) {
                if (m.getKind() != ElementKind.FIELD || m.getModifiers().contains(Modifier.STATIC) || m.getModifiers().contains(Modifier.TRANSIENT)) continue;
                if (links && Annotations.has(m, Rows.PACKAGE + "Link")) {
                    problem(e.getSimpleName() + "." + m.getSimpleName() + " is a @Link");
                    continue;
                }
                if (!readable(e, m)) problem(e.getSimpleName() + "." + m.getSimpleName() + " has no getter");
                text.append(m.getSimpleName()).append(':');
                add(env.getTypeUtils().asMemberOf(d, m));
            }
        }

        String hash() {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8)), 0, 6);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
