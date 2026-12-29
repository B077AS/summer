package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Converters;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;
import java.util.function.Function;

/** The subclass that acts on a component's {@code @Tx}, {@code @Cached} and {@code @Forgets} methods, calls from inside the class included. */
final class Subclass {
    static final String TX = Rows.PACKAGE + "Tx";

    private Subclass() { }

    /** The {@code @Tx} methods of a class and of what it inherits from, each once. */
    static List<ExecutableElement> methods(ProcessingEnvironment env, TypeElement type) {
        List<ExecutableElement> out = new ArrayList<>();
        for (ExecutableElement m : ElementFilter.methodsIn(env.getElementUtils().getAllMembers(type))) {
            if (Annotations.has(m, TX)) out.add(m);
        }
        return out;
    }

    static void write(Graph graph, Node node, Function<TypeMirror, String> name) {
        ProcessingEnvironment env = graph.env;
        TypeElement type = node.typeElement;
        String qualified = Entities.generatedName(env, type, node.subclass());
        String simple = qualified.substring(qualified.lastIndexOf('.') + 1);
        StringBuilder out = new StringBuilder("public final class " + simple + " extends " + type.getQualifiedName() + " {\n");
        if (node.cached.values().stream().anyMatch(c -> c.token() != null)) {
            out.append("    private static final io.github.b077as.json.Json77 JSON = io.github.b077as.json.Json77.builder().build();\n");
        }
        for (Caching.Cached c : node.cached.values()) cache(graph, out, c, name);
        if (!node.cached.isEmpty()) out.append('\n');

        StringJoiner parameters = new StringJoiner(", ", "(", ")");
        StringJoiner arguments = new StringJoiner(", ", "(", ")");
        for (var p : node.callable.getParameters()) {
            parameters.add(name.apply(p.asType()) + " " + p.getSimpleName());
            arguments.add(p.getSimpleName());
        }
        out.append("    public ").append(simple).append(parameters).append(thrown(node.callable.getThrownTypes(), name))
                .append(" {\n        super").append(arguments).append(";\n    }\n");

        java.util.Set<ExecutableElement> all = new java.util.LinkedHashSet<>(node.transactional);
        node.cached.values().forEach(c -> all.add(c.method()));
        all.addAll(node.forgetting.keySet());
        for (ExecutableElement m : all) {
            ExecutableType as = (ExecutableType) env.getTypeUtils().asMemberOf((DeclaredType) type.asType(), m);
            StringJoiner declared = new StringJoiner(", ", "(", ")");
            StringJoiner passed = new StringJoiner(", ", "(", ")");
            for (int i = 0; i < m.getParameters().size(); i++) {
                String parameter = name.apply(as.getParameterTypes().get(i));
                if (m.isVarArgs() && i == m.getParameters().size() - 1) parameter = parameter.substring(0, parameter.length() - 2) + "...";
                declared.add(parameter + " " + m.getParameters().get(i).getSimpleName());
                passed.add(m.getParameters().get(i).getSimpleName());
            }
            boolean nothing = as.getReturnType().getKind() == TypeKind.VOID;
            Caching.Cached cached = node.cached.values().stream().filter(c -> c.method().equals(m)).findFirst().orElse(null);
            String call = "super." + m.getSimpleName() + passed;
            out.append("\n    @Override ").append(m.getModifiers().contains(Modifier.PUBLIC) ? "public " : m.getModifiers().contains(Modifier.PROTECTED) ? "protected " : "")
                    .append(name.apply(as.getReturnType())).append(' ').append(m.getSimpleName()).append(declared).append(thrown(m.getThrownTypes(), name))
                    .append(" {\n");
            if (cached != null) {
                String key = passed.toString();
                out.append("        return ").append(cached.field()).append(".get(() -> ").append(call).append(key.equals("()") ? "" : ", " + key.substring(1, key.length() - 1)).append(");\n    }\n");
                continue;
            }
            // inside the transaction, so that what is forgotten is forgotten when it ends, before what waits for its commit
            StringBuilder body = new StringBuilder("        ").append(nothing ? "" : "return ").append(call).append(";\n");
            List<Caching.Forgotten> forgotten = node.forgetting.get(m);
            if (forgotten != null) body = forgetting(body.toString(), forgotten);
            if (node.transactional.contains(m)) {
                boolean readOnly = Annotations.value(Annotations.find(m, TX), "readOnly") == Boolean.TRUE;
                out.append("        ").append(nothing ? "" : "return ").append(Rows.PACKAGE).append("Transaction.call(").append(readOnly).append(limits(graph, m)).append(", () -> {\n")
                        .append(body.toString().indent(4))
                        .append(nothing ? "            return null;\n" : "").append("        });\n");
            } else {
                out.append(body);
            }
            out.append("    }\n");
        }
        out.append("}\n");
        Entities.source(env, qualified, out.toString(), type);
    }

    static String pool(ExecutableElement m) { return Annotations.value(Annotations.find(m, TX), "pool") instanceof String name ? name : ""; }

    private static void cache(Graph graph, StringBuilder out, Caching.Cached c, Function<TypeMirror, String> name) {
        String type = name.apply(c.returns());
        var text = graph.env.getElementUtils();
        String read = "(" + name.apply(c.kept()) + ") JSON.bind(JSON.parse(text), " + c.token() + ")";
        if (c.optional()) read = "java.util.Optional.ofNullable(" + read + ")";
        out.append("    private final io.github.b077as.summer.core.Cache<").append(type).append("> ").append(c.field()).append(" = io.github.b077as.summer.core.Caches.<").append(type)
                .append(">of(").append(text.getConstantExpression(c.name())).append(", java.time.Duration.ofNanos(").append(c.nanos()).append("L), ").append(c.max()).append(", ")
                .append(text.getConstantExpression(c.shape())).append(", ").append(c.problem() == null ? "null" : text.getConstantExpression(c.problem())).append(",\n            ")
                .append(c.token() == null ? "null, null" : "JSON::write, text -> " + read).append(");\n");
    }

    /** What is in {@code body}, and then what is forgotten, whatever it ended with. */
    private static StringBuilder forgetting(String body, List<Caching.Forgotten> forgotten) {
        StringBuilder out = new StringBuilder();
        out.append("        Throwable failed_ = null;\n        try {\n").append(body.indent(4)).append("        } catch (Throwable error_) {\n            failed_ = error_;\n            throw error_;\n")
                .append("        } finally {\n            io.github.b077as.summer.core.Cache.forgetting(failed_, () -> {\n");
        for (Caching.Forgotten f : forgotten) {
            out.append("                ");
            if (f.unless() != null) out.append("if (!(").append(f.unless()).append(")) ");
            out.append(f.cached().field()).append(f.arguments() == null ? ".forgetAll()" : ".forget(" + f.arguments() + ")").append(";\n");
        }
        out.append("            });\n        }\n");
        return out;
    }

    private static String limits(Graph graph, ExecutableElement m) {
        String timeout = timeout(graph, m);
        String pool = pool(m);
        if (pool.isEmpty()) return timeout;
        return (timeout.isEmpty() ? ", null" : timeout) + ", " + graph.env.getElementUtils().getConstantExpression(pool);
    }

    private static String timeout(Graph graph, ExecutableElement m) {
        if (!(Annotations.value(Annotations.find(m, TX), "timeout") instanceof String text) || text.isEmpty()) return "";
        try {
            Duration time = Converters.DURATION.parse().apply(text);
            if (!time.isNegative()) return ", java.time.Duration.ofNanos(" + time.toNanos() + "L)";
        } catch (RuntimeException notOne) {
            // said below
        }
        graph.error(m, "@Tx(timeout): '" + text + "' is not " + Converters.DURATION.expected());
        return "";
    }

    private static String thrown(List<? extends TypeMirror> types, Function<TypeMirror, String> name) {
        if (types.isEmpty()) return "";
        StringJoiner out = new StringJoiner(", ", " throws ", "");
        types.forEach(t -> out.add(name.apply(t)));
        return out.toString();
    }
}
