package io.github.b077as.summer.processor;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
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
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** Reads {@code @Table} classes and writes, for each, the class that describes it and reads and changes its objects. */
final class Entities {
    static final String TABLE = Rows.PACKAGE + "Table";
    private static final String D = Rows.PACKAGE;
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]{0,62}");

    static final class Field {
        String name;
        String column;
        TypeMirror type;            // as declared, Optional and all
        TypeMirror inner;           // without Optional
        Conversion conversion;      // of its own type into the column's, or null
        TypeMirror stored;          // what the column holds: inner, unless converted; null for JSON
        boolean optional;
        String kind;
        Element at;
        boolean nullable;
        boolean id;
        String role = "PLAIN";
        int length = 255;
        int precision = 19;
        int scale = 4;
        String otherwise;
        String was;
        final List<String> constants = new ArrayList<>();
        final Map<String, String> renamed = new LinkedHashMap<>();
        String getter;
        String setter;
    }

    static final class Relation {
        String name;
        boolean many;
        TypeElement target;
        List<String> fields;        // field names, of this class for one, of the target for many
        String onDelete = "RESTRICT";
        Element at;
        String getter;
        String setter;
    }

    static final class Entity {
        TypeElement type;
        String table;
        /** Which of the application's databases; empty for the main one. */
        String db = "";
        String was;
        final List<Field> fields = new ArrayList<>();
        final List<Relation> relations = new ArrayList<>();
        /** Columns, then whether unique. */
        final Map<List<String>, Boolean> indexes = new LinkedHashMap<>();
        /** Every field and relation in constructor order, or null when setters are used. */
        List<String> constructed;

        List<Field> keys() { return fields.stream().filter(f -> f.id).toList(); }

        Field field(String name) { return fields.stream().filter(f -> f.name.equals(name)).findFirst().orElse(null); }

        Relation relation(String name) { return relations.stream().filter(r -> r.name.equals(name)).findFirst().orElse(null); }
    }

    private final ProcessingEnvironment env;
    private final Map<TypeElement, Entity> entities = new HashMap<>();
    boolean failed;

    Entities(ProcessingEnvironment env) { this.env = env; }

    private void error(Element at, String message) {
        failed = true;
        env.getMessager().printMessage(Diagnostic.Kind.ERROR, message, at);
    }

    static String generatedName(ProcessingEnvironment env, TypeElement type, String suffix) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String name = type.getQualifiedName().toString();
        String flat = (pkg.isEmpty() ? name : name.substring(pkg.length() + 1)).replace('.', '_') + suffix;
        return pkg.isEmpty() ? flat : pkg + "." + flat;
    }

    static void source(ProcessingEnvironment env, String qualified, String body, Element from) {
        int dot = qualified.lastIndexOf('.');
        String source = (dot < 0 ? "" : "package " + qualified.substring(0, dot) + ";\n\n")
                + "// written by summer-processor\n@SuppressWarnings({\"unchecked\", \"rawtypes\", \"deprecation\", \"removal\"})\n" + body;
        try {
            JavaFileObject file = env.getFiler().createSourceFile(qualified, from);
            try (Writer w = file.openWriter()) {
                w.write(source);
            }
        } catch (IOException e) {
            env.getMessager().printMessage(Diagnostic.Kind.ERROR, "cannot write " + qualified + ": " + e.getMessage(), from);
        }
    }

    /** The entity this class describes, read once. Null, with an error, if it is not one. */
    Entity of(TypeElement type, Element at) {
        if (entities.containsKey(type)) return entities.get(type);
        AnnotationMirror table = Annotations.find(type, TABLE);
        if (table == null) {
            error(at, type.getSimpleName() + " is not a @Table");
            return null;
        }
        Entity e = read(type, table);
        if (e != null) table.getElementValues().forEach((k, v) -> {
            if (k.getSimpleName().contentEquals("db")) e.db = String.valueOf(v.getValue());
        });
        entities.put(type, e);
        if (e != null) for (Relation r : e.relations) check(e, r);
        return e;
    }

    private String name(String text, Element at) {
        if (!NAME.matcher(text).matches()) error(at, "\"" + text + "\" is not a name Summer writes: lower case letters, digits and _");
        return text;
    }

    private Entity read(TypeElement type, AnnotationMirror table) {
        boolean record = type.getKind() == ElementKind.RECORD;
        if (!record && type.getKind() != ElementKind.CLASS || type.getModifiers().contains(Modifier.ABSTRACT) || !type.getTypeParameters().isEmpty()) {
            error(type, "@Table goes on a record, or on a class that is not abstract or generic");
            return null;
        }
        for (Element e = type; e instanceof TypeElement; e = e.getEnclosingElement()) {
            if (e.getModifiers().contains(Modifier.PRIVATE)) {
                error(type, "a @Table cannot be private: the code that reads it could not see it");
                return null;
            }
        }
        Entity entity = new Entity();
        entity.type = type;
        String given = (String) Annotations.value(table, "value");
        entity.table = name(given == null || given.isEmpty() ? Rows.column(type.getSimpleName().toString()) : given, type);
        AnnotationMirror was = Annotations.find(type, D + "Was");
        if (was != null) entity.was = name((String) Annotations.value(was, "value"), type);

        List<String> order = new ArrayList<>();
        List<TypeElement> hierarchy = new ArrayList<>();
        for (TypeElement t = type; t != null && !t.getQualifiedName().toString().startsWith("java."); ) {
            hierarchy.addFirst(t);
            t = t.getSuperclass() instanceof DeclaredType d && d.asElement() instanceof TypeElement parent ? parent : null;
        }
        List<Element> members = new ArrayList<>();
        if (record) {
            members.addAll(type.getRecordComponents());
        } else {
            for (TypeElement t : hierarchy) {
                for (VariableElement f : ElementFilter.fieldsIn(t.getEnclosedElements())) {
                    if (!f.getModifiers().contains(Modifier.STATIC) && !f.getModifiers().contains(Modifier.TRANSIENT)) members.add(f);
                }
            }
        }
        for (Element member : members) {
            String name = member.getSimpleName().toString();
            TypeMirror declared = member instanceof javax.lang.model.element.RecordComponentElement c ? c.getAccessor().getReturnType() : member.asType();
            order.add(name);
            String getter = record ? name : getter(hierarchy, type, name, declared);
            String setter = record ? null : setter(hierarchy, type, name, declared);
            if (getter == null) {
                error(member, type.getSimpleName() + "." + name + " needs a getter (Lombok's @Data or @Getter), or make it transient");
                return null;
            }
            String container = declared instanceof DeclaredType d && d.asElement() instanceof TypeElement t ? t.getQualifiedName().toString() : "";
            if (container.equals(D + "One") || container.equals(D + "Many")) {
                Relation r = relation(member, name, (DeclaredType) declared, container.equals(D + "Many"));
                if (r == null) return null;
                r.getter = getter;
                r.setter = setter;
                entity.relations.add(r);
                continue;
            }
            if (Annotations.has(member, D + "Link")) {
                error(member, "@Link goes on a One<T> or a Many<T>");
                return null;
            }
            Field f = field(member, name, declared);
            if (f == null) return null;
            f.getter = getter;
            f.setter = setter;
            entity.fields.add(f);
        }
        if (!construction(entity, type, order)) return null;
        if (entity.keys().isEmpty()) {
            error(type, "a @Table needs an @Id field");
            return null;
        }
        indexes(entity, type, members);
        return entity;
    }

    private boolean construction(Entity entity, TypeElement type, List<String> order) {
        if (type.getKind() == ElementKind.RECORD) {
            entity.constructed = order;
            return true;
        }
        boolean allArguments = false;
        for (ExecutableElement c : ElementFilter.constructorsIn(type.getEnclosedElements())) {
            if (c.getModifiers().contains(Modifier.PRIVATE)) continue;
            if (c.getParameters().isEmpty()) {
                for (var f : entity.fields) {
                    if (f.setter == null) {
                        error(f.at, type.getSimpleName() + "." + f.name + " needs a setter (Lombok's @Data or @Setter)");
                        return false;
                    }
                }
                for (var r : entity.relations) {
                    if (r.setter == null) {
                        error(r.at, type.getSimpleName() + "." + r.name + " needs a setter (Lombok's @Data or @Setter)");
                        return false;
                    }
                }
                return true;
            }
            if (c.getParameters().size() == order.size()) allArguments |= inOrder(c, entity, order);
        }
        if (!allArguments) {
            error(type, type.getSimpleName() + " needs a constructor without arguments (Lombok's @NoArgsConstructor) or one with all its fields, in their order and with their names");
            return false;
        }
        entity.constructed = order;
        return true;
    }

    /** Two strings the other way round would compile, and swap their values. */
    private boolean inOrder(ExecutableElement constructor, Entity entity, List<String> order) {
        for (int i = 0; i < order.size(); i++) {
            VariableElement p = constructor.getParameters().get(i);
            Field f = entity.field(order.get(i));
            TypeMirror type = f != null ? f.type : entity.relation(order.get(i)).at.asType();
            var types = env.getTypeUtils();
            if (!types.isSameType(types.erasure(p.asType()), types.erasure(type))) return false;
            // a class from a jar may not have the names
            if (!p.getSimpleName().contentEquals(order.get(i)) && !p.getSimpleName().toString().matches("arg\\d+")) return false;
        }
        return true;
    }

    private static List<ExecutableElement> methods(List<TypeElement> hierarchy, TypeElement from, String name, int parameters, ProcessingEnvironment env) {
        String pkg = env.getElementUtils().getPackageOf(from).getQualifiedName().toString();
        List<ExecutableElement> out = new ArrayList<>();
        for (TypeElement t : hierarchy) {
            for (ExecutableElement m : ElementFilter.methodsIn(t.getEnclosedElements())) {
                if (!m.getSimpleName().contentEquals(name) || m.getParameters().size() != parameters) continue;
                if (m.getModifiers().contains(Modifier.STATIC) || m.getModifiers().contains(Modifier.PRIVATE)) continue;
                if (!m.getModifiers().contains(Modifier.PUBLIC) && !env.getElementUtils().getPackageOf(m).getQualifiedName().contentEquals(pkg)) continue;
                out.add(m);
            }
        }
        return out;
    }

    private static String capital(String s) { return Character.toUpperCase(s.charAt(0)) + s.substring(1); }

    private static boolean isPrefixed(String name, TypeMirror type) {
        return type.getKind() == TypeKind.BOOLEAN && name.length() > 2 && name.startsWith("is") && Character.isUpperCase(name.charAt(2));
    }

    private String getter(List<TypeElement> hierarchy, TypeElement from, String name, TypeMirror type) {
        List<String> names = isPrefixed(name, type) ? List.of(name)
                : type.getKind() == TypeKind.BOOLEAN ? List.of("is" + capital(name), "get" + capital(name), name) : List.of("get" + capital(name), name);
        for (String n : names) if (!methods(hierarchy, from, n, 0, env).isEmpty()) return n;
        return null;
    }

    private String setter(List<TypeElement> hierarchy, TypeElement from, String name, TypeMirror type) {
        String n = "set" + capital(isPrefixed(name, type) ? name.substring(2) : name);
        return methods(hierarchy, from, n, 1, env).isEmpty() ? null : n;
    }

    private Relation relation(Element member, String name, DeclaredType declared, boolean many) {
        AnnotationMirror link = Annotations.find(member, D + "Link");
        if (link == null) {
            error(member, name + " needs @Link(\"the key fields\")");
            return null;
        }
        if (declared.getTypeArguments().size() != 1 || !(declared.getTypeArguments().getFirst() instanceof DeclaredType t)) {
            error(member, "say which class: One<Room>");
            return null;
        }
        Relation r = new Relation();
        r.name = name;
        r.many = many;
        r.at = member;
        r.target = (TypeElement) t.asElement();
        r.fields = Annotations.strings(link, "value");
        if (Annotations.value(link, "onDelete") instanceof VariableElement constant) r.onDelete = constant.getSimpleName().toString();
        return r;
    }

    /** A relation needs the other class, so it is checked once this one is known: two may point at each other. */
    private void check(Entity e, Relation r) {
        Entity other = of(r.target, r.at);
        if (other == null) return;
        if (other != null && !other.db.equals(e.db)) {
            error(r.at, r.target.getSimpleName() + " is in another database than " + e.type.getSimpleName() + ": a relation cannot cross databases");
            return;
        }
        Entity holder = r.many ? other : e;
        List<Field> keys = (r.many ? e : other).keys();
        if (keys.size() != r.fields.size()) {
            error(r.at, "@Link names " + r.fields.size() + " fields, and the key it points to has " + keys.size());
            return;
        }
        for (int i = 0; i < keys.size(); i++) {
            Field f = holder.field(r.fields.get(i));
            if (f == null) {
                error(r.at, "@Link: " + holder.type.getSimpleName() + " has no field " + r.fields.get(i));
            } else if (!f.kind.equals(keys.get(i).kind)) {
                error(r.at, "@Link: " + f.name + " and the key " + keys.get(i).name + " are not of the same type");
            } else if (r.onDelete.equals("SET_NULL") && !f.nullable) {
                error(r.at, "onDelete = SET_NULL needs " + f.name + " to be @Nullable or Optional");
            }
        }
    }

    private static boolean annotatedNullable(Element member, TypeMirror type) {
        for (var list : List.of(member.getAnnotationMirrors(), type.getAnnotationMirrors())) {
            for (AnnotationMirror m : list) if (m.getAnnotationType().asElement().getSimpleName().contentEquals("Nullable")) return true;
        }
        return false;
    }

    private Field field(Element member, String name, TypeMirror declared) {
        Field f = new Field();
        f.name = name;
        f.at = member;
        f.type = declared;
        f.inner = declared;
        if (declared instanceof DeclaredType d && d.asElement() instanceof TypeElement t && t.getQualifiedName().contentEquals("java.util.Optional")) {
            f.optional = true;
            if (d.getTypeArguments().isEmpty()) {
                error(member, "say what is in " + name + ": Optional<String>");
                return null;
            }
            f.inner = d.getTypeArguments().getFirst();
        }
        AnnotationMirror column = Annotations.find(member, D + "Column");
        String given = (String) Annotations.value(column, "value");
        f.column = name(given == null || given.isEmpty() ? Rows.column(name) : given, member);
        if (Annotations.value(column, "precision") instanceof Integer p) f.precision = p;
        if (Annotations.value(column, "scale") instanceof Integer s) f.scale = s;
        for (String annotation : List.of(D + "Length", "io.github.b077as.summer.web.Length")) {
            for (var list : List.of(member.getAnnotationMirrors(), declared.getAnnotationMirrors())) {
                for (AnnotationMirror m : list) {
                    if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(annotation)
                            && Annotations.value(m, "max") instanceof Integer max) f.length = max;
                }
            }
        }
        f.nullable = f.optional || annotatedNullable(member, declared);
        if (f.nullable && f.inner.getKind().isPrimitive()) {
            error(member, name + " is a primitive and cannot be null: use the object type");
            return null;
        }
        f.id = Annotations.has(member, D + "Id");
        AnnotationMirror otherwise = Annotations.find(member, "io.github.b077as.summer.core.Default");
        if (otherwise != null) f.otherwise = (String) Annotations.value(otherwise, "value");
        AnnotationMirror was = Annotations.find(member, D + "Was");
        if (was != null) f.was = name(Rows.column((String) Annotations.value(was, "value")), member);
        if (Conversion.hidden(f.inner) != null) {
            error(member, name + " names " + Conversion.hidden(f.inner) + ", which is private: the code that reads it could not see it");
            return null;
        }
        f.conversion = Conversion.of(env, member, f.inner);
        if (f.conversion != null && f.conversion.problem() != null) {
            error(member, name + " " + f.conversion.problem());
            return null;
        }
        f.stored = f.conversion == null ? f.inner : f.conversion.column();
        f.kind = f.stored == null ? "json" : kind(f, f.stored, member);
        if (f.kind == null && f.conversion != null) {
            error(member, name + " is kept as a " + Conversion.name(f.stored) + ", and no column is one: text, numbers, booleans, enums, UUID, java.time or byte[]");
            return null;
        }
        if (f.kind == null) {
            error(member, "a @Table cannot store " + name + " of type " + declared
                    + ": text, numbers, booleans, enums, UUID, java.time, byte[], an Optional of one, or a @Link relation. @Json keeps any type as JSON, @As one of your own");
            return null;
        }
        for (String role : List.of("Created", "Updated", "Version")) {
            if (!Annotations.has(member, D + role)) continue;
            f.role = role.toUpperCase(java.util.Locale.ROOT);
            boolean fits = role.equals("Version") ? f.kind.equals("long") || f.kind.equals("int")
                    : f.kind.equals("instant") || f.kind.equals("offset") || f.kind.equals("datetime");
            if (!fits || f.optional || f.conversion != null) error(member, "@" + role + (role.equals("Version") ? " goes on a long or an int" : " goes on an Instant, OffsetDateTime or LocalDateTime"));
        }
        if (f.id && (f.nullable || f.kind.equals("bytes") || f.kind.equals("json") || !f.role.equals("PLAIN"))) error(member, "an @Id is a plain value that is never null");
        return f;
    }

    private String kind(Field f, TypeMirror t, Element member) {
        if (t.getKind().isPrimitive()) {
            return switch (t.getKind()) {
                case BOOLEAN -> "boolean";
                case INT -> "int";
                case LONG -> "long";
                case SHORT -> "short";
                case DOUBLE -> "double";
                case FLOAT -> "float";
                default -> null;
            };
        }
        if (t.getKind() == TypeKind.ARRAY) return ((javax.lang.model.type.ArrayType) t).getComponentType().getKind() == TypeKind.BYTE ? "bytes" : null;
        if (!(t instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement e)) return null;
        if (e.getKind() == ElementKind.ENUM) {
            for (Element c : e.getEnclosedElements()) {
                if (c.getKind() != ElementKind.ENUM_CONSTANT) continue;
                f.constants.add(c.getSimpleName().toString());
                AnnotationMirror was = Annotations.find(c, D + "Was");
                if (was != null) f.renamed.put(c.getSimpleName().toString(), (String) Annotations.value(was, "value"));
            }
            return "enum";
        }
        return switch (e.getQualifiedName().toString()) {
            case "java.lang.String" -> Annotations.has(member, D + "Text") ? "text" : "string";
            case "java.lang.Boolean" -> "boolean";
            case "java.lang.Integer" -> "int";
            case "java.lang.Long" -> "long";
            case "java.lang.Short" -> "short";
            case "java.lang.Double" -> "double";
            case "java.lang.Float" -> "float";
            case "java.math.BigDecimal" -> "decimal";
            case "java.util.UUID" -> "uuid";
            case "java.time.LocalDate" -> "date";
            case "java.time.LocalTime" -> "time";
            case "java.time.LocalDateTime" -> "datetime";
            case "java.time.OffsetDateTime" -> "offset";
            case "java.time.Instant" -> "instant";
            default -> null;
        };
    }

    private static final String JSON_INDEX = "a @Json field cannot be @Unique or have an @Index: the databases differ too much. Write the index in a change file";

    private void indexes(Entity entity, TypeElement type, List<Element> members) {
        for (Element member : members) {
            Field f = entity.field(member.getSimpleName().toString());
            if (f == null) continue;
            if (f.kind.equals("json") && (Annotations.has(member, D + "Unique") || Annotations.has(member, D + "Index"))) error(member, JSON_INDEX);
            if (Annotations.has(member, D + "Unique")) entity.indexes.put(List.of(f.column), true);
            AnnotationMirror index = Annotations.find(member, D + "Index");
            if (index != null) entity.indexes.merge(List.of(f.column), Annotations.value(index, "unique") == Boolean.TRUE, Boolean::logicalOr);
        }
        List<AnnotationMirror> whole = new ArrayList<>();
        AnnotationMirror one = Annotations.find(type, D + "Index");
        if (one != null) whole.add(one);
        if (Annotations.value(Annotations.find(type, D + "Indexes"), "value") instanceof List<?> many) {
            for (Object o : many) whole.add((AnnotationMirror) ((AnnotationValue) o).getValue());
        }
        for (AnnotationMirror index : whole) {
            List<String> columns = new ArrayList<>();
            for (String name : Annotations.strings(index, "value")) {
                Field f = entity.field(name);
                if (f == null) error(type, "@Index: " + type.getSimpleName() + " has no field " + name);
                else columns.add(f.column);
                if (f != null && f.kind.equals("json")) error(type, JSON_INDEX);
            }
            if (columns.isEmpty()) error(type, "@Index on a class names its fields");
            else entity.indexes.merge(columns, Annotations.value(index, "unique") == Boolean.TRUE, Boolean::logicalOr);
        }
        // a key that a relation points from is looked up often, and no database indexes it by itself
        for (Relation r : entity.relations) {
            if (r.many) continue;
            List<String> columns = r.fields.stream().map(entity::field).filter(f -> f != null).map(f -> f.column).toList();
            List<String> primary = entity.keys().stream().map(f -> f.column).toList();
            boolean covered = columns.size() <= primary.size() && primary.subList(0, columns.size()).equals(columns)
                    || entity.indexes.keySet().stream().anyMatch(i -> i.size() >= columns.size() && i.subList(0, columns.size()).equals(columns));
            if (!covered && !columns.isEmpty()) entity.indexes.put(columns, false);
        }
    }

    // ------------------------------------------------------------------ writing

    private static String list(List<String> items) {
        StringJoiner out = new StringJoiner(", ", "java.util.List.of(", ")");
        items.forEach(out::add);
        return out.toString();
    }

    private String erased(TypeMirror t) { return env.getTypeUtils().erasure(t).toString().replaceAll("@[\\w.]+(\\([^)]*\\))? ?", ""); }

    private static String read(Field f, Conversion.Constants constants) {
        String at = "row.column(\"" + f.column + "\")";
        String raw = switch (f.kind) {
            case "string", "text" -> "row.text(" + at + ")";
            case "int" -> "row.integer(" + at + ")";
            case "long" -> "row.whole(" + at + ")";
            case "short" -> "row.small(" + at + ")";
            case "double" -> "row.number(" + at + ")";
            case "float" -> "row.single(" + at + ")";
            case "boolean" -> "row.bool(" + at + ")";
            case "decimal" -> "row.decimal(" + at + ")";
            case "uuid" -> "row.uuid(" + at + ")";
            case "date" -> "row.date(" + at + ")";
            case "time" -> "row.time(" + at + ")";
            case "datetime" -> "row.dateTime(" + at + ")";
            case "offset" -> "row.offset(" + at + ")";
            case "instant" -> "row.instant(" + at + ")";
            case "bytes" -> "row.bytes(" + at + ")";
            case "json" -> "row.json(" + at + ")";
            default -> "row.constant(" + at + ", " + ((TypeElement) ((DeclaredType) f.stored).asElement()).getQualifiedName() + ".class)";
        };
        raw = constants.read(f.conversion, raw);
        if (f.optional) return "java.util.Optional.ofNullable(" + raw + ")";
        return f.inner.getKind().isPrimitive() ? "row.required(" + raw + ", \"" + f.column + "\")" : raw;
    }

    /** {@code value} as the type of the field. */
    private String cast(Field f, String value, Conversion.Constants constants) {
        if (f.conversion != null) return constants.read(f.conversion, "(" + cast(f, f.stored, value) + ")");
        return cast(f, f.inner, value);
    }

    private String cast(Field f, TypeMirror type, String value) {
        if (type.getKind() == TypeKind.LONG) return "((java.lang.Number) " + value + ").longValue()";
        if (type.getKind() == TypeKind.INT) return "((java.lang.Number) " + value + ").intValue()";
        if (f.kind.equals("long")) return value + " == null ? null : java.lang.Long.valueOf(((java.lang.Number) " + value + ").longValue())";
        if (f.kind.equals("int")) return value + " == null ? null : java.lang.Integer.valueOf(((java.lang.Number) " + value + ").intValue())";
        return "(" + erased(type) + ") " + value;
    }

    /** A copy of {@code row} with one constructor argument replaced, or the same object changed through its setter. */
    private String replaced(Entity e, String name, String value, String setter) {
        if (e.constructed == null) return "{ row." + setter + "(" + value + "); yield row; }";
        StringJoiner arguments = new StringJoiner(", ", "new " + e.type.getQualifiedName() + "(", ");");
        for (String member : e.constructed) {
            Field f = e.field(member);
            arguments.add(member.equals(name) ? value : "row." + (f != null ? f.getter : e.relation(member).getter) + "()");
        }
        return arguments.toString();
    }

    void write(Entity e) {
        String type = e.type.getQualifiedName().toString();
        String qualified = generatedName(env, e.type, "_Table");
        String simple = qualified.substring(qualified.lastIndexOf('.') + 1);
        String model = D + "Model";
        Conversion.Constants constants = new Conversion.Constants();

        StringJoiner fields = new StringJoiner(",\n                        ", "java.util.List.of(\n                        ", ")");
        List<Field> keys = e.keys();
        for (Field f : e.fields) {
            boolean generated = f.id && keys.size() == 1 && (f.kind.equals("uuid") || f.kind.equals("long") || f.kind.equals("int"));
            StringJoiner renamed = new StringJoiner(", ", "java.util.Map.ofEntries(", ")");
            f.renamed.forEach((now, before) -> renamed.add("java.util.Map.entry(" + WiringWriter.quote(now) + ", " + WiringWriter.quote(before) + ")"));
            fields.add("new " + model + ".Field(" + WiringWriter.quote(f.column) + ", \"" + f.kind + "\", " + f.length + ", " + f.precision + ", " + f.scale
                    + ", " + f.nullable + ", " + f.id + ", " + generated + ", " + (f.otherwise == null ? "null" : WiringWriter.quote(f.otherwise)) + ", "
                    + (f.was == null ? "null" : WiringWriter.quote(f.was)) + ", " + list(f.constants.stream().map(WiringWriter::quote).toList()) + ", "
                    + renamed + ", " + model + ".Role." + f.role + ")");
        }
        List<String> indexes = new ArrayList<>();
        e.indexes.forEach((columns, unique) -> indexes.add("new " + model + ".IndexOn(" + list(columns.stream().map(WiringWriter::quote).toList()) + ", " + unique + ")"));
        List<String> relations = new ArrayList<>();
        for (Relation r : e.relations) {
            Entity holder = r.many ? entities.get(r.target) : e;
            relations.add("new " + model + ".Relation(\"" + r.name + "\", " + r.many + ", " + r.target.getQualifiedName() + ".class, "
                    + list(r.fields.stream().map(n -> WiringWriter.quote(holder.field(n).column)).toList()) + ", " + D + "OnDelete." + r.onDelete + ")");
        }

        StringBuilder out = new StringBuilder("public final class " + simple + " {\n")
                .append("    public static void register(").append(Rows.DB).append(" db) {\n")
                .append("        db.register(new ").append(model).append('<').append(type).append(">(").append(type).append(".class, ")
                .append(WiringWriter.quote(e.table)).append(", ").append(e.was == null ? "null" : WiringWriter.quote(e.was)).append(",\n                ")
                .append(fields).append(",\n                ").append(list(indexes)).append(",\n                ").append(list(relations))
                .append(",\n                ").append(simple).append("::read, ").append(simple).append("::values, ")
                .append(simple).append("::set, ").append(simple).append("::attach));\n    }\n\n");

        out.append("    private static ").append(type).append(" read(").append(D).append("Cursor row) throws java.sql.SQLException {\n");
        if (e.constructed == null) {
            out.append("        ").append(type).append(" made = new ").append(type).append("();\n");
            for (Field f : e.fields) out.append("        made.").append(f.setter).append('(').append(read(f, constants)).append(");\n");
            for (Relation r : e.relations) {
                out.append("        made.").append(r.setter).append('(').append(D).append(r.many ? "Many" : "One")
                        .append(".notLoaded(\"").append(r.name).append("\"));\n");
            }
            out.append("        return made;\n");
        } else {
            StringJoiner arguments = new StringJoiner(",\n                ", "        return new " + type + "(\n                ", ");\n");
            for (String member : e.constructed) {
                Field f = e.field(member);
                arguments.add(f != null ? read(f, constants) : D + (e.relation(member).many ? "Many" : "One") + ".notLoaded(\"" + member + "\")");
            }
            out.append(arguments);
        }
        out.append("    }\n\n");

        StringJoiner values = new StringJoiner(", ", "new java.lang.Object[] {", "}");
        for (Field f : e.fields) values.add(f.optional && f.conversion != null ? constants.writeOptional(f.conversion, "row." + f.getter + "()") : constants.write(f.conversion, "row." + f.getter + "()"));
        out.append("    private static java.lang.Object[] values(").append(type).append(" row) {\n        return ").append(values).append(";\n    }\n\n");

        out.append("    private static ").append(type).append(" set(").append(type).append(" row, int index, java.lang.Object value) {\n")
                .append("        return switch (index) {\n");
        for (int i = 0; i < e.fields.size(); i++) {
            Field f = e.fields.get(i);
            if (!f.id && f.role.equals("PLAIN")) continue;
            String body = replaced(e, f.name, cast(f, "value", constants), f.setter);
            out.append("            case ").append(i).append(" -> ").append(body).append('\n');
        }
        out.append("            default -> throw new java.lang.IllegalArgumentException();\n        };\n    }\n\n");

        out.append("    private static ").append(type).append(" attach(").append(type).append(" row, int index, java.lang.Object value) {\n");
        if (e.relations.isEmpty()) {
            out.append("        throw new java.lang.IllegalArgumentException();\n    }\n}\n");
        } else {
            out.append("        return switch (index) {\n");
            for (int i = 0; i < e.relations.size(); i++) {
                Relation r = e.relations.get(i);
                String wrapper = D + (r.many ? "Many<" : "One<") + r.target.getQualifiedName() + ">";
                out.append("            case ").append(i).append(" -> ").append(replaced(e, r.name, "(" + wrapper + ") value", r.setter)).append('\n');
            }
            out.append("            default -> throw new java.lang.IllegalArgumentException();\n        };\n    }\n}\n");
        }
        out.insert(out.indexOf("{\n") + 2, constants.write());
        source(env, qualified, out.toString(), e.type);
    }
}
