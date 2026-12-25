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

/** The subclass that runs a component's {@code @Tx} methods in a transaction, calls from inside the class included. */
final class TxSubclass {
    static final String TX = Rows.PACKAGE + "Tx";

    private TxSubclass() { }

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
        String qualified = Entities.generatedName(env, type, "_Tx");
        String simple = qualified.substring(qualified.lastIndexOf('.') + 1);
        StringBuilder out = new StringBuilder("public final class " + simple + " extends " + type.getQualifiedName() + " {\n");

        StringJoiner parameters = new StringJoiner(", ", "(", ")");
        StringJoiner arguments = new StringJoiner(", ", "(", ")");
        for (var p : node.callable.getParameters()) {
            parameters.add(name.apply(p.asType()) + " " + p.getSimpleName());
            arguments.add(p.getSimpleName());
        }
        out.append("    public ").append(simple).append(parameters).append(thrown(node.callable.getThrownTypes(), name))
                .append(" {\n        super").append(arguments).append(";\n    }\n");

        for (ExecutableElement m : node.transactional) {
            ExecutableType as = (ExecutableType) env.getTypeUtils().asMemberOf((DeclaredType) type.asType(), m);
            StringJoiner declared = new StringJoiner(", ", "(", ")");
            StringJoiner passed = new StringJoiner(", ", "(", ")");
            for (int i = 0; i < m.getParameters().size(); i++) {
                String parameter = name.apply(as.getParameterTypes().get(i));
                if (m.isVarArgs() && i == m.getParameters().size() - 1) parameter = parameter.substring(0, parameter.length() - 2) + "...";
                declared.add(parameter + " " + m.getParameters().get(i).getSimpleName());
                passed.add(m.getParameters().get(i).getSimpleName());
            }
            boolean readOnly = Annotations.value(Annotations.find(m, TX), "readOnly") == Boolean.TRUE;
            boolean nothing = as.getReturnType().getKind() == TypeKind.VOID;
            out.append("\n    @Override ").append(m.getModifiers().contains(Modifier.PUBLIC) ? "public " : m.getModifiers().contains(Modifier.PROTECTED) ? "protected " : "")
                    .append(name.apply(as.getReturnType())).append(' ').append(m.getSimpleName()).append(declared).append(thrown(m.getThrownTypes(), name))
                    .append(" {\n        ").append(nothing ? "" : "return ").append(Rows.PACKAGE).append("Transaction.call(").append(readOnly).append(limits(graph, m)).append(", () -> {\n            ")
                    .append(nothing ? "" : "return ").append("super.").append(m.getSimpleName()).append(passed).append(";\n")
                    .append(nothing ? "            return null;\n" : "").append("        });\n    }\n");
        }
        out.append("}\n");
        Entities.source(env, qualified, out.toString(), type);
    }

    static String pool(ExecutableElement m) { return Annotations.value(Annotations.find(m, TX), "pool") instanceof String name ? name : ""; }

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
