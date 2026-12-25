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

    private static String name(TypeMirror t) { return Conversion.name(t); }

    private static String qualified(TypeMirror t) {
        return t instanceof DeclaredType d && d.asElement() instanceof TypeElement e ? e.getQualifiedName().toString() : "";
    }

    /** Types that queries take or give as JSON: a native image has to keep them. */
    final List<TypeMirror> json = new ArrayList<>();
    private Conversion.Constants constants = new Conversion.Constants();

    private Conversion conversion(Element member, TypeMirror type, Element at, String name) {
        Conversion c = Conversion.of(env, member, type);
        if (c == null) return null;
        if (c.problem() != null) error(at, name + " " + c.problem());
        else if (c.json()) json.add(type);
        return c;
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
        constants = new Conversion.Constants();
        if (!env.getElementUtils().getPackageOf(repo).equals(env.getElementUtils().getPackageOf(entity.type))) {
            for (Element e = entity.type; e instanceof TypeElement; e = e.getEnclosingElement()) {
                if (e.getModifiers().contains(Modifier.PUBLIC)) continue;
                error(repo, e.getSimpleName() + " is in another package than " + repo.getSimpleName() + ": make it public");
                return false;
            }
        }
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
                    : redeclared(entity, m, (ExecutableType) env.getTypeUtils().asMemberOf((DeclaredType) repo.asType(), m), repo);
            if (body == null) ok = false;
            else methods.append(body);
        }
        if (!ok) return false;

        String out = "public final class " + simple + " extends " + D + "TableRepo<" + type + ", " + name(key) + "> implements "
                + repo.getQualifiedName() + " {\n" + constants.write()
                + "    public " + simple + "(" + Rows.DB + " db) {\n        super(db);\n" + setup + "    }\n\n"
                + "    @Override protected java.lang.Class<" + type + "> summerType() { return " + type + ".class; }\n\n"
                + "    @Override protected java.lang.Object[] summerParts(" + name(key) + " key) { return " + parts + "; }\n"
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
            if (!name(id).equals(name(key))) {
                error(repo, "the @Id of " + entity.type.getSimpleName() + " is a " + name(id) + ": extends Repo<" + entity.type.getSimpleName() + ", that>");
                return null;
            }
            return "new java.lang.Object[] {" + constants.write(keys.getFirst().conversion, "key") + "}";
        }
        if (key instanceof DeclaredType d && d.asElement() instanceof TypeElement record && record.getKind() == ElementKind.RECORD
                && record.getRecordComponents().size() == keys.size()) {
            StringJoiner out = new StringJoiner(", ", "new java.lang.Object[] {", "}");
            for (Entities.Field f : keys) {
                var match = record.getRecordComponents().stream().filter(c -> c.getSimpleName().contentEquals(f.name)).findFirst().orElse(null);
                if (match == null || !name(match.getAccessor().getReturnType()).equals(name(f.inner))) break;
                out.add(constants.write(f.conversion, "key." + f.name + "()"));
            }
            if (out.toString().split("key\\.", -1).length - 1 == keys.size()) return out.toString();
        }
        StringJoiner wanted = new StringJoiner(", ", "record Key(", ")");
        keys.forEach(f -> wanted.add(name(f.inner) + " " + f.name));
        error(repo, entity.type.getSimpleName() + " has a composite key: use " + wanted + " as the second type of Repo");
        return null;
    }

    /** Its own name could hide something that the generated code names. */
    private static String argument(int i) { return "summer" + i; }

    private String signature(ExecutableElement m, ExecutableType type) {
        StringJoiner parameters = new StringJoiner(", ", "(", ")");
        for (int i = 0; i < m.getParameters().size(); i++) {
            String parameter = name(type.getParameterTypes().get(i));
            if (m.isVarArgs() && i == m.getParameters().size() - 1) parameter = parameter.substring(0, parameter.length() - 2) + "...";
            parameters.add(parameter + " " + argument(i));
        }
        return "\n    @Override public " + name(type.getReturnType()) + " " + m.getSimpleName() + parameters + " {\n";
    }

    private List<String> loads(Entities.Entity entity, ExecutableElement m) {
        List<String> names = Annotations.strings(Annotations.find(m, D + "Load"), "value");
        for (String n : names) {
            Entities.Entity at = entity;
            for (String step : n.split("\\.", -1)) {
                Entities.Relation r = at.relation(step);
                if (r == null) {
                    error(m, "@Load: " + at.type.getSimpleName() + " has no relation " + step);
                    return null;
                }
                at = entities.of(r.target, m);
                if (at == null) return null;
            }
        }
        return names;
    }

    /** {@code find} and {@code all} declared again, to say what to load with them. */
    private String redeclared(Entities.Entity entity, ExecutableElement m, ExecutableType declared, TypeElement repo) {
        boolean known = ElementFilter.methodsIn(env.getElementUtils().getTypeElement(REPO).getEnclosedElements()).stream()
                .anyMatch(of -> env.getElementUtils().overrides(m, of, repo));
        String method = known ? m.getSimpleName().toString() : "";
        List<String> loads = loads(entity, m);
        if (loads == null) return null;
        String type = entity.type.getQualifiedName().toString();
        if (method.equals("find") && m.getParameters().size() == 1) {
            return signature(m, declared) + "        return super.find(" + argument(0) + ").map(summerRow -> "
                    + loaded("java.util.List.of(summerRow)", type, loads) + ".getFirst());\n    }\n";
        }
        if (method.equals("all") && m.getParameters().isEmpty()) {
            return signature(m, declared) + "        return " + loaded("super.all()", type, loads) + ";\n    }\n";
        }
        if (method.equals("all") && m.getParameters().size() == 1) {
            return signature(m, declared) + "        var summerPage = super.all(" + argument(0) + ");\n"
                    + "        return new " + PAGE + "<>(" + loaded("summerPage.items()", type, loads) + ", summerPage.number(), summerPage.size(), summerPage.total());\n    }\n";
        }
        if (method.equals("each") && m.getParameters().size() == 1) {
            return signature(m, declared) + "        summerEach(" + argument(0) + loadNames(loads) + ");\n    }\n";
        }
        error(m, m.getSimpleName() + " needs @Query: methods are not derived from their names");
        return null;
    }

    private static String loadNames(List<String> loads) {
        StringBuilder out = new StringBuilder();
        loads.forEach(n -> out.append(", ").append(WiringWriter.quote(n)));
        return out.toString();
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
        Conversion c = conversion(null, element.asType(), at, name);
        if (c != null) {
            if (c.problem() != null) return false;
            String raw = c.json() ? "row.json(1)" : Rows.readAt(env, c.column(), "", "1");
            if (raw == null) return false;
            String line = "        db.register(" + name + ".class, row -> " + constants.read(c, raw) + ");\n";
            if (setup.indexOf(line) < 0) setup.append(line);
            return true;
        }
        if (element.getKind() == ElementKind.ENUM) {
            String line = "        db.register(" + name + ".class, row -> row.constant(1, " + name + ".class));\n";
            if (setup.indexOf(line) < 0) setup.append(line);
            return true;
        }
        if (Annotations.has(element, Rows.ROW) || element.getKind() == ElementKind.RECORD) {       // a library's @Row has to be registered here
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

    /** What is bound for a parameter, and the class that its null has. */
    private record Bound(String value, String kind) { }

    private Bound bound(Entities.Entity entity, String sql, VariableElement p, TypeMirror declared, String argument) {
        String name = p.getSimpleName().toString();
        boolean optional = qualified(declared).equals("java.util.Optional");
        TypeMirror inner = declared;
        if (optional) {
            List<? extends TypeMirror> of = ((DeclaredType) declared).getTypeArguments();
            if (of.isEmpty()) return refused(p, "say what is in " + name + ": Optional<String>");
            inner = upper(of.getFirst());
        }
        TypeMirror each = element(inner);
        boolean list = each != null && inner.getKind() != TypeKind.ARRAY;
        if (list && Annotations.has(p, Conversion.AS)) {        // on a list it can mean each
            Conversion c = Conversion.of(env, p, each);
            if (c.problem() == null && !optional && collection(inner)) return new Bound(constants.writeAll(c, argument), null);
        }
        Conversion c = conversion(p, inner, p, name);
        if (c != null) {
            if (c.problem() != null) return null;
            return new Bound(optional ? constants.writeOptional(c, argument) : constants.write(c, argument), c.json() ? null : typeOfNull(c.column()));
        }
        if (each == null) {
            if (!bindable(inner)) return refused(p, "no column is a " + name(inner) + ": give " + name + " a value, a list of them, @Json, or an @As of your own");
            return forgotten(entity, p, inner) ? null : new Bound(argument, inner.getKind().isPrimitive() ? null : typeOfNull(inner));
        }
        Conversion of = conversion(null, each, p, name);
        if (of != null && of.problem() != null) return null;
        if (!list) {
            // some databases have arrays: any(:ids)
            boolean in = java.util.regex.Pattern.compile("(?i)\\bin\\s*\\(\\s*:" + java.util.regex.Pattern.quote(name) + "\\b").matcher(sql).find();
            return in || of != null || optional || !bindable(each) ? refused(p, "take a Collection, not an array: " + name) : new Bound(argument, null);
        }
        if (optional) return refused(p, name + " is an Optional list: leave the Optional out, an empty list matches nothing");
        if (!collection(inner)) return refused(p, "take a Collection: " + name + " is a " + name(inner));
        if (of != null) return new Bound(constants.writeAll(of, argument), null);
        if (!bindable(each)) return refused(p, "no column is a " + name(each) + ": give " + name + " values, @Json, or an @As of your own");
        return forgotten(entity, p, each) ? null : new Bound(argument, null);
    }

    private Bound refused(Element at, String message) {
        error(at, message);
        return null;
    }

    /** An enum that a field keeps in its own way, and this does not: the query would quietly find nothing. */
    private boolean forgotten(Entities.Entity entity, Element at, TypeMirror type) {
        if (!(type instanceof DeclaredType d) || d.asElement().getKind() != ElementKind.ENUM) return false;
        for (Entities.Field f : entity.fields) {
            if (f.conversion == null || !name(f.inner).equals(name(type))) continue;
            error(at, "the field " + f.name + " keeps a " + d.asElement().getSimpleName() + " in its own way, and this does not: put the annotation on "
                    + (at.getKind() == ElementKind.PARAMETER ? "this parameter too, or on " : "") + d.asElement().getSimpleName() + " itself");
            return true;
        }
        return false;
    }

    private static TypeMirror upper(TypeMirror t) {
        return t instanceof javax.lang.model.type.WildcardType w && w.getExtendsBound() != null ? w.getExtendsBound() : t;
    }

    private boolean collection(TypeMirror t) {
        return env.getTypeUtils().isAssignable(env.getTypeUtils().erasure(t), env.getTypeUtils().erasure(env.getElementUtils().getTypeElement("java.util.Collection").asType()));
    }

    /** What a list or an array is of, or null if it is neither; of a raw one, itself. */
    private TypeMirror element(TypeMirror t) {
        if (t instanceof javax.lang.model.type.ArrayType a) return a.getComponentType().getKind() == TypeKind.BYTE ? null : a.getComponentType();
        if (!(t instanceof DeclaredType d)) return null;
        if (qualified(t).equals("java.lang.Iterable")) return d.getTypeArguments().isEmpty() ? t : upper(d.getTypeArguments().getFirst());
        for (TypeMirror parent : env.getTypeUtils().directSupertypes(t)) {
            TypeMirror found = element(parent);
            if (found != null) return found;
        }
        return null;
    }

    /** What a driver can be given as it is. */
    private static boolean bindable(TypeMirror t) {
        if (t.getKind().isPrimitive() || t instanceof javax.lang.model.type.ArrayType a && a.getComponentType().getKind() == TypeKind.BYTE) return true;
        if (t instanceof javax.lang.model.type.WildcardType) return true;       // Collection<?>
        if (!(t instanceof DeclaredType d)) return false;
        if (d.asElement().getKind() == ElementKind.ENUM) return true;
        String name = qualified(t);
        return List.of("java.math.", "java.time.", "java.sql.", "org.postgresql.").stream().anyMatch(name::startsWith)
                || name.startsWith("java.lang.") && !name.equals("java.lang.Iterable") || name.equals("java.util.UUID") || name.equals("java.util.Date");
    }

    private static final Set<String> CHANGES = Set.of("insert", "update", "delete", "merge", "replace", "truncate", "create", "alter", "drop");
    /** With a number as the return type these give one; of any other statement it is how many rows it changed. */
    private static final Set<String> READS = Set.of("select", "with", "values", "table", "show", "explain", "describe", "desc", "pragma", "call");

    private String query(Entities.Entity entity, ExecutableElement m, ExecutableType type, AnnotationMirror annotation, StringBuilder setup) {
        if (!m.getTypeParameters().isEmpty()) {
            error(m, "a query says which types it takes and returns: " + m.getSimpleName() + " cannot have its own <" + m.getTypeParameters().getFirst() + ">");
            return null;
        }
        String sql = (String) Annotations.value(annotation, "value");
        StringBuilder bare = new StringBuilder();
        List<String> used = names(sql, m, bare);
        if (used == null) return null;
        List<String> bound = new ArrayList<>();
        List<String> types = new ArrayList<>();
        String page = null;
        String each = null;
        TypeMirror eachRow = null;
        StringBuilder binds = new StringBuilder();
        for (int i = 0; i < m.getParameters().size(); i++) {
            VariableElement p = m.getParameters().get(i);
            String parameter = p.getSimpleName().toString();
            if (qualified(type.getParameterTypes().get(i)).equals(PAGE_REQUEST)) {
                if (page != null) {
                    error(p, "one PageRequest is enough");
                    return null;
                }
                page = argument(i);
                continue;
            }
            if (qualified(type.getParameterTypes().get(i)).equals("java.util.function.Consumer")) {
                if (each != null) {
                    error(p, "the rows go to one Consumer");
                    return null;
                }
                each = argument(i);
                List<? extends TypeMirror> of = ((DeclaredType) type.getParameterTypes().get(i)).getTypeArguments();
                eachRow = of.isEmpty() ? null : of.getFirst() instanceof javax.lang.model.type.WildcardType w ? w.getSuperBound() : of.getFirst();
                continue;
            }
            if (!used.contains(parameter)) {
                error(p, "the SQL has no :" + parameter);
                return null;
            }
            bound.add(parameter);
            Bound given = bound(entity, sql, p, type.getParameterTypes().get(i), argument(i));
            if (given == null) return null;
            types.add(given.kind());
            binds.append(".bind(\"").append(parameter).append("\", ").append(given.value())
                    .append(given.kind() == null ? "" : ", " + given.kind() + ".class").append(')');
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
                || first.equals("with") && text.matches("(?s).*\\b((insert(\\s+or\\s+\\w+)?|replace)\\s+into|delete\\s+from|merge\\s+into|update\\b.*\\bset)\\b.*"))
                && !text.matches("(?s).*\\breturning\\b.*");
        boolean update = returns.getKind() == TypeKind.VOID || changes || counts && !READS.contains(first) && !CHANGES.contains(first);
        String row = null;      // the type of a row, for the check at startup
        List<String> loads = loads(entity, m);
        if (loads == null) return null;

        String body;
        if (each != null) {
            if (!(eachRow instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement element) || !d.getTypeArguments().isEmpty() || !readable(element, m, setup)) {
                if (!entities.failed) error(m, "a Consumer is given a @Table, a record or a single value: Consumer<" + entity.type.getSimpleName() + ">");
                return null;
            }
            if (Conversion.of(env, null, eachRow) == null && forgotten(entity, m, eachRow)) return null;
            if (returns.getKind() != TypeKind.VOID && returns.getKind() != TypeKind.LONG || page != null || changes) {
                error(m, "a query that hands its rows to a Consumer reads them, and returns void, or how many there were as a long");
                return null;
            }
            if (!loads.isEmpty() && !element.equals(entity.type)) {
                error(m, "@Load works on the repository's own " + entity.type.getSimpleName());
                return null;
            }
            row = element.getQualifiedName().toString();
            body = "        " + (returns.getKind() == TypeKind.VOID ? "" : "return ") + statement + ".each(" + row + ".class, " + each + loadNames(loads) + ");\n";
        } else if (update) {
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
            if (Set.of("java.util.List", "java.util.Optional", PAGE).contains(container) && ((DeclaredType) returns).getTypeArguments().isEmpty()) {
                error(m, "say what is in it: " + container.substring(container.lastIndexOf('.') + 1) + "<" + entity.type.getSimpleName() + ">");
                return null;
            }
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
            if (Conversion.of(env, null, item) == null && forgotten(entity, m, item)) return null;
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
