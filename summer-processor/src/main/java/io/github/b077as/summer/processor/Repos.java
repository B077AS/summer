package io.github.b077as.summer.processor;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.tools.Diagnostic;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

/** Writes the class behind an {@code interface ... extends Repo<T, K>}. */
final class Repos {
    static final String REPO = Rows.PACKAGE + "Repo";
    private static final String D = Rows.PACKAGE;
    private static final String PAGE = "io.github.b077as.summer.core.Page";
    private static final String PAGE_REQUEST = "io.github.b077as.summer.core.PageRequest";

    private final ProcessingEnvironment env;
    private final Entities entities;
    /** Records a query returns that have no {@code @Row}: their reader is written too. */
    final Set<TypeElement> rows = new LinkedHashSet<>();
    final Set<TypeElement> tables = new LinkedHashSet<>();

    Repos(ProcessingEnvironment env, Entities entities) {
        this.env = env;
        this.entities = entities;
    }

    private void error(Element at, String message) {
        entities.failed = true;
        env.getMessager().printMessage(Diagnostic.Kind.ERROR, message, at);
    }

    /** The {@code Repo<T, K>} that an interface is, or null. */
    DeclaredType repoOf(TypeMirror t) {
        if (t instanceof DeclaredType d && ((TypeElement) d.asElement()).getQualifiedName().contentEquals(REPO)) return d;
        for (TypeMirror parent : env.getTypeUtils().directSupertypes(t)) {
            DeclaredType found = repoOf(parent);
            if (found != null) return found;
        }
        return null;
    }

    private String name(TypeMirror t) {
        if (t instanceof DeclaredType d && d.asElement() instanceof TypeElement e) {
            if (d.getTypeArguments().isEmpty()) return e.getQualifiedName().toString();
            StringJoiner args = new StringJoiner(", ", "<", ">");
            d.getTypeArguments().forEach(a -> args.add(name(a)));
            return e.getQualifiedName() + args.toString();
        }
        if (t.getKind() == TypeKind.ARRAY) return name(((javax.lang.model.type.ArrayType) t).getComponentType()) + "[]";
        return t.getKind().name().toLowerCase(java.util.Locale.ROOT);
    }

    private static String qualified(TypeMirror t) {
        return t instanceof DeclaredType d && d.asElement() instanceof TypeElement e ? e.getQualifiedName().toString() : "";
    }

    /** The database of the repository being written. */
    private String database = "";

    /** Checks the interface and writes its class. False if it cannot be written. */
    boolean write(TypeElement repo, Element at) {
        DeclaredType shape = repoOf(repo.asType());
        if (shape.getTypeArguments().size() != 2 || !(shape.getTypeArguments().getFirst() instanceof DeclaredType rowType)) {
            error(repo, "say what the repository holds: extends Repo<User, UUID>");
            return false;
        }
        Entities.Entity entity = entities.of((TypeElement) rowType.asElement(), repo);
        if (entity == null) return false;
        register(entity);
        database = entity.db;
        String type = entity.type.getQualifiedName().toString();
        TypeMirror key = shape.getTypeArguments().get(1);
        String parts = parts(repo, entity, key);
        if (parts == null) return false;

        String generated = Entities.generatedName(env, repo, "_Repo");
        String simple = generated.substring(generated.lastIndexOf('.') + 1);
        StringBuilder methods = new StringBuilder();
        StringBuilder setup = new StringBuilder();
        boolean ok = true;
        for (ExecutableElement m : ElementFilter.methodsIn(env.getElementUtils().getAllMembers(repo))) {
            if (!m.getModifiers().contains(Modifier.ABSTRACT)) continue;
            TypeElement owner = (TypeElement) m.getEnclosingElement();
            if (owner.getQualifiedName().contentEquals(REPO)) continue;
            AnnotationMirror query = Annotations.find(m, D + "Query");
            String body = query != null ? query(entity, m, (ExecutableType) env.getTypeUtils().asMemberOf((DeclaredType) repo.asType(), m), query, setup)
                    : redeclared(entity, m);
            if (body == null) ok = false;
            else methods.append(body);
        }
        if (!ok) return false;

        String out = "public final class " + simple + " extends " + D + "TableRepo<" + type + ", " + name(key) + "> implements "
                + repo.getQualifiedName() + " {\n"
                + "    public " + simple + "(" + Rows.DB + " db) {\n        super(db);\n" + setup + "    }\n\n"
                + "    @Override protected java.lang.Class<" + type + "> type() { return " + type + ".class; }\n\n"
                + "    @Override protected java.lang.Object[] parts(" + name(key) + " key) { return " + parts + "; }\n"
                + methods + "}\n";
        Entities.source(env, generated, out, repo);
        return true;
    }

    /** The entity, and everything its relations lead to. */
    void register(Entities.Entity e) {
        if (e == null || !tables.add(e.type)) return;
        for (Entities.Relation r : e.relations) register(entities.of(r.target, r.at));
    }

    private String parts(TypeElement repo, Entities.Entity entity, TypeMirror key) {
        List<Entities.Field> keys = entity.keys();
        if (keys.size() == 1) {
            TypeMirror id = keys.getFirst().inner;
            if (id.getKind().isPrimitive()) id = env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) id).asType();
            if (!qualified(id).equals(qualified(key))) {
                error(repo, "the @Id of " + entity.type.getSimpleName() + " is a " + qualified(id) + ": extends Repo<" + entity.type.getSimpleName() + ", that>");
                return null;
            }
            return "new java.lang.Object[] {key}";
        }
        if (key instanceof DeclaredType d && d.asElement() instanceof TypeElement record && record.getKind() == ElementKind.RECORD
                && record.getRecordComponents().size() == keys.size()) {
            StringJoiner out = new StringJoiner(", ", "new java.lang.Object[] {", "}");
            for (Entities.Field f : keys) {
                var match = record.getRecordComponents().stream().filter(c -> c.getSimpleName().contentEquals(f.name)).findFirst().orElse(null);
                if (match == null || !env.getTypeUtils().isSameType(env.getTypeUtils().erasure(match.getAccessor().getReturnType()),
                        env.getTypeUtils().erasure(f.inner))) {
                    break;
                }
                out.add("key." + f.name + "()");
            }
            if (out.toString().split("key\\.", -1).length - 1 == keys.size()) return out.toString();
        }
        StringJoiner wanted = new StringJoiner(", ", "record Key(", ")");
        keys.forEach(f -> wanted.add(env.getTypeUtils().erasure(f.inner) + " " + f.name));
        error(repo, entity.type.getSimpleName() + " has a composite key: use " + wanted + " as the second type of Repo");
        return null;
    }

    private String signature(ExecutableElement m, ExecutableType type) {
        StringJoiner parameters = new StringJoiner(", ", "(", ")");
        for (int i = 0; i < m.getParameters().size(); i++) {
            String parameter = name(type.getParameterTypes().get(i));
            if (m.isVarArgs() && i == m.getParameters().size() - 1) parameter = parameter.substring(0, parameter.length() - 2) + "...";
            parameters.add(parameter + " " + m.getParameters().get(i).getSimpleName());
        }
        return "\n    @Override public " + name(type.getReturnType()) + " " + m.getSimpleName() + parameters + " {\n";
    }

    private List<String> loads(Entities.Entity entity, ExecutableElement m) {
        List<String> names = Annotations.strings(Annotations.find(m, D + "Load"), "value");
        for (String n : names) {
            if (entity.relation(n) == null) {
                error(m, "@Load: " + entity.type.getSimpleName() + " has no relation " + n);
                return null;
            }
        }
        return names;
    }

    /** {@code find} and {@code all} declared again, to say what to load with them. */
    private String redeclared(Entities.Entity entity, ExecutableElement m) {
        String method = m.getSimpleName().toString();
        List<String> loads = loads(entity, m);
        if (loads == null) return null;
        String type = entity.type.getQualifiedName().toString();
        ExecutableType declared = (ExecutableType) m.asType();
        if (method.equals("find") && m.getParameters().size() == 1) {
            return signature(m, declared) + "        return super.find(" + m.getParameters().getFirst().getSimpleName() + ").map(summerRow -> "
                    + loaded("java.util.List.of(summerRow)", type, loads) + ".getFirst());\n    }\n";
        }
        if (method.equals("all") && m.getParameters().isEmpty()) {
            return signature(m, declared) + "        return " + loaded("super.all()", type, loads) + ";\n    }\n";
        }
        if (method.equals("all") && m.getParameters().size() == 1) {
            return signature(m, declared) + "        var summerPage = super.all(" + m.getParameters().getFirst().getSimpleName() + ");\n"
                    + "        return new " + PAGE + "<>(" + loaded("summerPage.items()", type, loads) + ", summerPage.number(), summerPage.size(), summerPage.total());\n    }\n";
        }
        error(m, method + " needs @Query: methods are not derived from their names");
        return null;
    }

    private static String loaded(String rows, String type, List<String> loads) {
        if (loads.isEmpty()) return rows;
        StringJoiner names = new StringJoiner(", ");
        loads.forEach(n -> names.add(WiringWriter.quote(n)));
        return "this.db.load(" + rows + ", " + type + ".class, " + names + ")";
    }

    /** How one row of this type is read, registering what needs it. Null if it cannot be. */
    private boolean readable(TypeElement element, ExecutableElement at, StringBuilder setup) {
        String name = element.getQualifiedName().toString();
        if (Annotations.has(element, Entities.TABLE)) {
            Entities.Entity other = entities.of(element, at);
            register(other);
            if (other != null && !other.db.equals(database)) {
                error(at, element.getSimpleName() + " is in another database than this repository: its query cannot read it");
                return false;
            }
            return other != null;
        }
        if (element.getKind() == ElementKind.ENUM) {
            String line = "        db.register(" + name + ".class, row -> row.constant(1, " + name + ".class));\n";
            if (setup.indexOf(line) < 0) setup.append(line);
            return true;
        }
        if (Annotations.has(element, Rows.ROW)) return true;
        if (element.getKind() == ElementKind.RECORD) {
            rows.add(element);
            return true;
        }
        return Set.of("java.lang.String", "java.lang.Integer", "java.lang.Long", "java.lang.Double", "java.lang.Boolean", "java.math.BigDecimal",
                "java.util.UUID", "java.time.Instant", "java.time.LocalDate", "java.time.LocalTime", "java.time.LocalDateTime",
                "java.time.OffsetDateTime").contains(name);
    }

    /** The class a null of this parameter has, or null where it cannot matter. */
    private static String typeOfNull(TypeMirror t) {
        if (!(t instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement e)) return null;
        if (e.getQualifiedName().contentEquals("java.util.Optional") && !d.getTypeArguments().isEmpty()) return typeOfNull(d.getTypeArguments().getFirst());
        String name = e.getQualifiedName().toString();
        if (e.getKind() == ElementKind.ENUM) return "java.lang.String";
        return name.startsWith("java.lang.") || name.startsWith("java.time.") || name.equals("java.util.UUID") || name.equals("java.math.BigDecimal")
                ? name : null;
    }

    private static final Set<String> CHANGES = Set.of("insert", "update", "delete", "merge", "replace", "truncate", "create", "alter", "drop");
    /** With a number as the return type these give one; of any other statement it is how many rows it changed. */
    private static final Set<String> READS = Set.of("select", "with", "values", "table", "show", "explain", "describe", "desc", "pragma", "call");

    private String query(Entities.Entity entity, ExecutableElement m, ExecutableType type, AnnotationMirror annotation, StringBuilder setup) {
        String sql = (String) Annotations.value(annotation, "value");
        StringBuilder bare = new StringBuilder();
        List<String> used = names(sql, m, bare);
        if (used == null) return null;
        List<String> bound = new ArrayList<>();
        List<String> types = new ArrayList<>();
        String page = null;
        StringBuilder binds = new StringBuilder();
        for (int i = 0; i < m.getParameters().size(); i++) {
            VariableElement p = m.getParameters().get(i);
            String parameter = p.getSimpleName().toString();
            if (qualified(type.getParameterTypes().get(i)).equals(PAGE_REQUEST)) {
                page = parameter;
                continue;
            }
            if (!used.contains(parameter)) {
                error(p, "the SQL has no :" + parameter);
                return null;
            }
            bound.add(parameter);
            TypeMirror as = type.getParameterTypes().get(i);
            String kind = as.getKind().isPrimitive() ? null : typeOfNull(as);
            types.add(kind);
            binds.append(".bind(\"").append(parameter).append("\", ").append(parameter)
                    .append(kind == null ? "" : ", " + kind + ".class").append(')');
        }
        for (String n : used) {
            if (!bound.contains(n)) {
                error(m, "nothing is bound to :" + n + ": " + m.getSimpleName() + " has no parameter of that name");
                return null;
            }
        }
        String statement = "this.db.sql(" + WiringWriter.quote(sql) + ")" + binds;
        TypeMirror returns = type.getReturnType();
        String text = bare.toString().replaceFirst("^[\\s(]+", "").toLowerCase(java.util.Locale.ROOT);
        String first = text.split("[^a-z]", 2)[0];
        boolean counts = returns.getKind() == TypeKind.VOID || returns.getKind() == TypeKind.INT || returns.getKind() == TypeKind.LONG
                || returns.getKind() == TypeKind.BOOLEAN;
        boolean changes = (CHANGES.contains(first)
                || first.equals("with") && text.matches("(?s).*\\b(insert\\s+into|delete\\s+from|merge\\s+into|update\\b.*\\bset)\\b.*"))
                && !text.matches("(?s).*\\breturning\\b.*");
        boolean update = returns.getKind() == TypeKind.VOID || changes || counts && !READS.contains(first) && !CHANGES.contains(first);
        String row = null;      // the type of a row, for the check at startup
        List<String> loads = loads(entity, m);
        if (loads == null) return null;

        String body;
        if (update) {
            if (!counts) {
                error(m, "a statement that changes rows returns void, int, long or boolean");
                return null;
            }
            if (page != null || !loads.isEmpty()) {
                error(m, "a statement that returns no rows has no page and nothing to @Load");
                return null;
            }
            body = "        " + switch (returns.getKind()) {
                case VOID -> statement + ".update()";
                case BOOLEAN -> "return " + statement + ".update() > 0";
                default -> "return " + statement + ".update()";
            } + ";\n";
        } else {
            String container = qualified(returns);
            TypeMirror item = container.equals("java.util.List") || container.equals("java.util.Optional") || container.equals(PAGE)
                    ? ((DeclaredType) returns).getTypeArguments().getFirst() : returns;
            if (returns.getKind().isPrimitive() && returns.getKind() != TypeKind.VOID) {
                item = env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) returns).asType();
            }
            if (!(item instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement element) || !d.getTypeArguments().isEmpty()
                    || !readable(element, m, setup)) {
                if (!entities.failed) error(m, "a query returns a @Table, a record or a single value, alone or in a List, Optional or Page");
                return null;
            }
            row = element.getQualifiedName().toString();
            if (!loads.isEmpty() && !element.equals(entity.type)) {
                error(m, "@Load works on the repository's own " + entity.type.getSimpleName());
                return null;
            }
            if (container.equals(PAGE) != (page != null)) {
                error(m, "a method that returns a Page takes a PageRequest, and only such a method");
                return null;
            }
            if (container.equals(PAGE) && !text.matches("(?s).*\\border\\s+by\\b.*")) {
                error(m, "a query for a Page needs an order by: without one a row can be on two pages, or on none");
                return null;
            }
            if (container.equals(PAGE)) {
                String paged = statement + ".page(" + row + ".class, " + page + ")";
                body = loads.isEmpty() ? "        return " + paged + ";\n"
                        : "        var summerPage = " + paged + ";\n        return new " + PAGE + "<>(" + loaded("summerPage.items()", row, loads)
                                + ", summerPage.number(), summerPage.size(), summerPage.total());\n";
            } else if (container.equals("java.util.List")) {
                body = "        return " + loaded(statement + ".list(" + row + ".class)", row, loads) + ";\n";
            } else if (container.equals("java.util.Optional")) {
                body = "        return " + statement + ".find(" + row + ".class)"
                        + (loads.isEmpty() ? "" : ".map(summerRow -> " + loaded("java.util.List.of(summerRow)", row, loads) + ".getFirst())") + ";\n";
            } else {
                String one = statement + ".one(" + row + ".class)";
                body = "        return " + (loads.isEmpty() ? one : loaded("java.util.List.of(" + one + ")", row, loads) + ".getFirst()") + ";\n";
            }
        }
        setup.append("        db.check(").append(WiringWriter.quote(m.getEnclosingElement().getSimpleName() + "." + m.getSimpleName())).append(", ")
                .append(WiringWriter.quote(sql)).append(", new java.lang.String[] {")
                .append(String.join(", ", bound.stream().map(WiringWriter::quote).toList())).append("}, new java.lang.Class<?>[] {")
                .append(String.join(", ", types.stream().map(t -> t == null ? "null" : t + ".class").toList())).append("}, ")
                .append(row == null ? "null" : row + ".class").append(");\n");
        return signature(m, type) + body + "    }\n";
    }

    private static int dollarQuoted(String text, int i) {
        if (i > 0 && Character.isJavaIdentifierPart(text.charAt(i - 1))) return 0;
        int open = i + 1;
        while (open < text.length() && (Character.isLetter(text.charAt(open)) || text.charAt(open) == '_'
                || open > i + 1 && Character.isDigit(text.charAt(open)))) open++;
        if (open >= text.length() || text.charAt(open) != '$') return 0;
        String tag = text.substring(i, open + 1);
        int close = text.indexOf(tag, open + 1);
        return close < 0 ? text.length() : close + tag.length();
    }

    /** The {@code :name}s of a statement, skipping what is in quotes and comments, as the runtime does. {@code bare} is given the rest. */
    private List<String> names(String text, ExecutableElement at, StringBuilder bare) {
        Set<String> out = new LinkedHashSet<>();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : 0;
            int end = -1;
            if (c == '\'' || c == '"' || c == '`') {
                end = text.indexOf(c, i + 1);
                end = end < 0 ? text.length() : end + 1;
            } else if (c == '-' && next == '-') {
                end = text.indexOf('\n', i);
                end = end < 0 ? text.length() : end;
            } else if (c == '/' && next == '*') {
                end = text.indexOf("*/", i + 2);
                end = end < 0 ? text.length() : end + 2;
            } else if (c == '$' && dollarQuoted(text, i) > 0) {
                end = dollarQuoted(text, i);
            } else if (c == ':' && next == ':') {
                end = i + 2;
            } else if (c == ':' && Character.isJavaIdentifierStart(next)) {
                end = i + 1;
                while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) end++;
                out.add(text.substring(i + 1, end));
            } else if (c == '?' && next == '?') {
                end = i + 2;
            } else if (c == '?') {
                error(at, "write :name, not ?, in a @Query (and ?? for an operator with a ?, such as PostgreSQL's)");
                return null;
            }
            bare.append(end >= 0 ? ' ' : c);
            i = end >= 0 ? end : i + 1;
        }
        return new ArrayList<>(out);
    }
}
