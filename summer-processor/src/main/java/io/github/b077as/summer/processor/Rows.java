package io.github.b077as.summer.processor;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.io.IOException;
import java.io.Writer;
import java.util.Locale;
import java.util.StringJoiner;

/** Writes the class that reads a {@code @Row} record from a result, so that nothing reflects at run time. */
final class Rows {
    static final String PACKAGE = "io.github.b077as.summer.data.";
    static final String ROW = PACKAGE + "Row";
    static final String DB = PACKAGE + "Db";

    private Rows() { }

    static String generatedName(ProcessingEnvironment env, TypeElement row) {
        String pkg = env.getElementUtils().getPackageOf(row).getQualifiedName().toString();
        String name = row.getQualifiedName().toString();
        String flat = (pkg.isEmpty() ? name : name.substring(pkg.length() + 1)).replace('.', '_') + "_Row";
        return pkg.isEmpty() ? flat : pkg + "." + flat;
    }

    /** {@code createdAt} is the column {@code created_at}. */
    static String column(String component) {
        return component.replaceAll("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])", "_").toLowerCase(Locale.ROOT);
    }

    static void compile(ProcessingEnvironment env, TypeElement row) {
        var messager = env.getMessager();
        if (row.getKind() != ElementKind.RECORD || !row.getTypeParameters().isEmpty() || row.getRecordComponents().isEmpty()) {
            messager.printMessage(Diagnostic.Kind.ERROR, "@Row goes on a record that has components and is not generic", row);
            return;
        }
        for (var e = (javax.lang.model.element.Element) row; e instanceof TypeElement; e = e.getEnclosingElement()) {
            if (e.getModifiers().contains(Modifier.PRIVATE)) {
                messager.printMessage(Diagnostic.Kind.ERROR, "a @Row record cannot be private: the code that reads it could not see it", row);
                return;
            }
        }
        StringJoiner arguments = new StringJoiner(",\n                ");
        StringBuilder columns = new StringBuilder();
        for (RecordComponentElement c : row.getRecordComponents()) {
            String name = c.getSimpleName().toString();
            String read = read(env, c.getAccessor().getReturnType(), column(name));
            if (read == null) {
                messager.printMessage(Diagnostic.Kind.ERROR, "a @Row cannot read " + name + " of type " + c.getAccessor().getReturnType()
                        + ": text, numbers, booleans, enums, UUID, java.time, byte[], or an Optional of one", c);
                return;
            }
            arguments.add(read);
            columns.append(", \"").append(column(name)).append('"');
        }
        String qualified = generatedName(env, row);
        int dot = qualified.lastIndexOf('.');
        String simple = qualified.substring(dot + 1);
        String type = row.getQualifiedName().toString();
        String source = (dot < 0 ? "" : "package " + qualified.substring(0, dot) + ";\n\n")
                + "// written by summer-processor\n"
                + "@SuppressWarnings(\"all\")\n"
                + "public final class " + simple + " {\n"
                + "    public static void register(" + DB + " db) {\n"
                + "        db.register(" + type + ".class, row -> new " + type + "(\n                " + arguments + ")" + columns + ");\n"
                + "    }\n"
                + "}\n";
        try {
            JavaFileObject file = env.getFiler().createSourceFile(qualified, row);
            try (Writer w = file.openWriter()) {
                w.write(source);
            }
        } catch (IOException e) {
            messager.printMessage(Diagnostic.Kind.ERROR, "cannot write " + qualified + ": " + e.getMessage(), row);
        }
    }

    private static String read(ProcessingEnvironment env, TypeMirror type, String column) {
        String at = "row.column(\"" + column + "\")";
        if (type.getKind().isPrimitive()) {
            String method = switch (type.getKind()) {
                case BOOLEAN -> "bool";
                case INT -> "integer";
                case LONG -> "whole";
                case DOUBLE -> "number";
                case FLOAT -> "single";
                case SHORT -> "small";
                case BYTE -> "tiny";
                default -> null;
            };
            return method == null ? null : "row.required(row." + method + "(" + at + "), \"" + column + "\")";
        }
        if (type.getKind() == TypeKind.ARRAY) {
            return type.toString().equals("byte[]") ? "row.bytes(" + at + ")" : null;
        }
        if (!(type instanceof DeclaredType declared)) return null;
        TypeElement element = (TypeElement) declared.asElement();
        String name = element.getQualifiedName().toString();
        if (name.equals("java.util.Optional")) {
            TypeMirror inner = declared.getTypeArguments().getFirst();
            if (inner.getKind() != TypeKind.DECLARED && inner.getKind() != TypeKind.ARRAY || inner.toString().startsWith("java.util.Optional")) return null;
            String value = read(env, inner, column);
            return value == null ? null : "java.util.Optional.ofNullable(" + value + ")";
        }
        if (element.getKind() == ElementKind.ENUM) return "row.constant(" + at + ", " + name + ".class)";
        String method = switch (name) {
            case "java.lang.String" -> "text";
            case "java.lang.Boolean" -> "bool";
            case "java.lang.Integer" -> "integer";
            case "java.lang.Long" -> "whole";
            case "java.lang.Double" -> "number";
            case "java.lang.Float" -> "single";
            case "java.lang.Short" -> "small";
            case "java.lang.Byte" -> "tiny";
            case "java.math.BigDecimal" -> "decimal";
            case "java.util.UUID" -> "uuid";
            case "java.time.LocalDate" -> "date";
            case "java.time.LocalTime" -> "time";
            case "java.time.LocalDateTime" -> "dateTime";
            case "java.time.OffsetDateTime" -> "offset";
            case "java.time.Instant" -> "instant";
            default -> null;
        };
        return method == null ? null : "row." + method + "(" + at + ")";
    }
}
