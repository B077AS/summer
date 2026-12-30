package io.github.b077as.summer.processor;

import io.github.b077as.json.bind.NamingStrategy;

import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The JSON shape of Java types, as json77 writes and reads them: records, classes (fields and getters), its annotations,
 * sealed types, and the constraint annotations. Named types go to {@code components}.
 */
final class Schemas {
    private static final String JSON = "io.github.b077as.json.annotation.";

    private final Graph graph;
    private final DocStore docs;
    private final Map<String, Object> components = new LinkedHashMap<>();
    private final Map<String, String> names = new LinkedHashMap<>();
    private final NamingStrategy global;

    /** @param global how properties are named when a class does not say: {@code json77.naming} */
    Schemas(Graph graph, DocStore docs, NamingStrategy global) {
        this.graph = graph;
        this.docs = docs;
        this.global = global;
    }

    Map<String, Object> components() { return components; }

    static Map<String, Object> map(Object... entries) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) out.put((String) entries[i], entries[i + 1]);
        return out;
    }

    private static AnnotationMirror find(List<? extends AnnotationMirror> annotations, String qualified) {
        for (AnnotationMirror m : annotations) {
            if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(qualified)) return m;
        }
        return null;
    }

    static Object attribute(AnnotationMirror m, String name, Object otherwise) {
        if (m != null) {
            for (var e : m.getElementValues().entrySet()) if (e.getKey().getSimpleName().contentEquals(name)) return e.getValue().getValue();
        }
        return otherwise;
    }

    private boolean is(TypeMirror t, String name) {
        TypeElement wanted = graph.elements.getTypeElement(name);
        return wanted != null && graph.types.isAssignable(graph.types.erasure(t), graph.types.erasure(wanted.asType()));
    }

    /** The argument a type gives to a generic supertype: {@code V} of a map that is some {@code Map<K, V>}. */
    private TypeMirror argumentOf(TypeMirror t, String supertype, int index) {
        TypeElement wanted = graph.elements.getTypeElement(supertype);
        List<TypeMirror> todo = new ArrayList<>(List.of(t));
        for (int i = 0; i < todo.size(); i++) {
            TypeMirror each = todo.get(i);
            if (each instanceof DeclaredType d && d.asElement().equals(wanted)) {
                return d.getTypeArguments().size() > index ? d.getTypeArguments().get(index) : null;
            }
            todo.addAll(graph.types.directSupertypes(each));
        }
        return null;
    }

    /** The schema of a value of this type, with the constraints written on it. */
    Map<String, Object> of(TypeMirror t) {
        if (t == null) return map();
        List<? extends AnnotationMirror> annotations = t.getAnnotationMirrors();
        Map<String, Object> schema = shape(t);
        constrain(schema, annotations);
        return schema;
    }

    private void constrain(Map<String, Object> schema, List<? extends AnnotationMirror> annotations) {
        AnnotationMirror length = find(annotations, Routes.WEB + "Length");
        if (length != null) {
            String unit = "array".equals(schema.get("type")) ? "Items" : "Length";
            int min = (Integer) attribute(length, "min", 0);
            int max = (Integer) attribute(length, "max", Integer.MAX_VALUE);
            if (min > 0) schema.put("min" + unit, min);
            if (max < Integer.MAX_VALUE) schema.put("max" + unit, max);
        }
        AnnotationMirror range = find(annotations, Routes.WEB + "Range");
        if (range != null) {
            long min = (Long) attribute(range, "min", Long.MIN_VALUE);
            long max = (Long) attribute(range, "max", Long.MAX_VALUE);
            if (min > Long.MIN_VALUE) schema.put("minimum", min);
            if (max < Long.MAX_VALUE) schema.put("maximum", max);
        }
        AnnotationMirror pattern = find(annotations, Routes.WEB + "Pattern");
        if (pattern != null) schema.put("pattern", attribute(pattern, "value", ""));
        if (find(annotations, Routes.WEB + "Email") != null) schema.put("format", "email");
    }

    private Map<String, Object> shape(TypeMirror t) {
        if (t instanceof WildcardType w) return w.getExtendsBound() == null ? map() : of(w.getExtendsBound());
        switch (t.getKind()) {
            case BOOLEAN -> { return map("type", "boolean"); }
            case BYTE, SHORT, INT -> { return map("type", "integer", "format", "int32"); }
            case LONG -> { return map("type", "integer", "format", "int64"); }
            case FLOAT -> { return map("type", "number", "format", "float"); }
            case DOUBLE -> { return map("type", "number", "format", "double"); }
            case CHAR -> { return map("type", "string", "minLength", 1, "maxLength", 1); }
            case ARRAY -> {
                TypeMirror component = ((ArrayType) t).getComponentType();
                if (component.getKind() == TypeKind.BYTE) return map("type", "string", "contentEncoding", "base64");
                return map("type", "array", "items", of(component));
            }
            case DECLARED -> { }
            default -> { return map(); }
        }
        DeclaredType declared = (DeclaredType) t;
        TypeElement e = (TypeElement) declared.asElement();
        String name = e.getQualifiedName().toString();
        switch (name) {
            case "java.lang.String", "java.lang.CharSequence" -> { return map("type", "string"); }
            case "java.lang.Boolean" -> { return map("type", "boolean"); }
            case "java.lang.Byte", "java.lang.Short", "java.lang.Integer" -> { return map("type", "integer", "format", "int32"); }
            case "java.lang.Long" -> { return map("type", "integer", "format", "int64"); }
            case "java.lang.Float" -> { return map("type", "number", "format", "float"); }
            case "java.lang.Double" -> { return map("type", "number", "format", "double"); }
            case "java.lang.Character" -> { return map("type", "string", "minLength", 1, "maxLength", 1); }
            case "java.math.BigInteger" -> { return map("type", "integer"); }
            case "java.math.BigDecimal", "java.lang.Number" -> { return map("type", "number"); }
            case "java.util.UUID" -> { return map("type", "string", "format", "uuid"); }
            case "java.time.Instant", "java.time.OffsetDateTime", "java.time.ZonedDateTime", "java.util.Date" -> {
                return map("type", "string", "format", "date-time");
            }
            case "java.time.LocalDate" -> { return map("type", "string", "format", "date"); }
            case "java.time.LocalDateTime" -> { return map("type", "string", "examples", List.of("2026-01-31T13:45:00")); }
            case "java.time.LocalTime" -> { return map("type", "string", "examples", List.of("13:45:00")); }
            case "java.time.Duration" -> { return map("type", "string", "examples", List.of("PT1H30M")); }
            case "java.net.URI", "java.net.URL" -> { return map("type", "string", "format", "uri"); }
            case "java.lang.Object" -> { return map(); }
            case "java.util.Optional" -> {
                return declared.getTypeArguments().size() == 1 ? of(declared.getTypeArguments().getFirst()) : map();
            }
            default -> { }
        }
        if (is(t, "java.util.Map")) {
            TypeMirror value = argumentOf(t, "java.util.Map", 1);
            return map("type", "object", "additionalProperties", value == null ? map() : of(value));
        }
        if (is(t, "java.lang.Iterable")) {
            TypeMirror element = argumentOf(t, "java.lang.Iterable", 0);
            Map<String, Object> array = map("type", "array", "items", element == null ? map() : of(element));
            if (is(t, "java.util.Set")) array.put("uniqueItems", true);
            return array;
        }
        if (e.getKind() == ElementKind.ENUM) return reference(declared, this::enumeration);
        // a JDK class, or a JSON tree: nothing to say
        if (name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("io.github.b077as.json.")) return map();
        return reference(declared, this::object);
    }

    private interface Definer {
        Map<String, Object> define(DeclaredType type);
    }

    /** A {@code $ref} to the named schema of this type, defining it the first time; a type may contain itself. */
    private Map<String, Object> reference(DeclaredType type, Definer definer) {
        String key = type.toString().replaceAll("@\\S+ ", "");
        String name = names.get(key);
        if (name == null) {
            StringBuilder wanted = new StringBuilder(type.asElement().getSimpleName());
            for (int i = 0; i < type.getTypeArguments().size(); i++) {
                TypeMirror argument = type.getTypeArguments().get(i);
                String simple = argument instanceof DeclaredType d ? d.asElement().getSimpleName().toString()
                        : argument.getKind().name().toLowerCase(java.util.Locale.ROOT);
                wanted.append(i == 0 ? "Of" : "And").append(simple);
            }
            name = wanted.toString();
            // Problem is the name of Summer's own error body
            for (int n = 2; name.equals("Problem") || names.containsValue(name); n++) name = wanted + "_" + n;
            names.put(key, name);
            components.put(name, map());   // held while it is being defined
            components.put(name, definer.define(type));
        }
        return map("$ref", "#/components/schemas/" + name);
    }

    private void describe(Map<String, Object> schema, Element e) {
        AnnotationMirror doc = find(e.getAnnotationMirrors(), "io.github.b077as.summer.openapi.Doc");
        String text = doc != null ? (String) attribute(doc, "value", "") : null;
        String comment = docs.doc(e);
        if (comment != null) {
            Javadoc javadoc = Javadoc.parse(comment);
            if (javadoc.text() != null) {
                if (text != null && !text.isEmpty()) graph.error(e, "the description of " + e.getSimpleName() + " is written twice: in Javadoc and in @Doc");
                text = javadoc.text();
            }
        }
        if (text != null && !text.isEmpty()) schema.put("description", text);
    }

    private Map<String, Object> enumeration(DeclaredType type) {
        List<Object> values = new ArrayList<>();
        NamingStrategy naming = naming(type.asElement(), NamingStrategy.AS_IS);
        for (Element constant : type.asElement().getEnclosedElements()) {
            if (constant.getKind() != ElementKind.ENUM_CONSTANT) continue;
            AnnotationMirror property = find(constant.getAnnotationMirrors(), JSON + "JsonProperty");
            String named = (String) attribute(property, "value", "");
            values.add(!named.isEmpty() ? named : naming.translate(constant.getSimpleName().toString()));
        }
        Map<String, Object> schema = map("type", "string", "enum", values);
        describe(schema, type.asElement());
        return schema;
    }

    private static NamingStrategy naming(Element type, NamingStrategy otherwise) {
        AnnotationMirror naming = find(type.getAnnotationMirrors(), JSON + "JsonNaming");
        Object value = attribute(naming, "value", null);
        return value == null ? otherwise : NamingStrategy.valueOf(((VariableElement) value).getSimpleName().toString());
    }

    private Map<String, Object> object(DeclaredType type) {
        TypeElement e = (TypeElement) type.asElement();
        if (e.getModifiers().contains(Modifier.SEALED) || find(e.getAnnotationMirrors(), JSON + "JsonSubTypes") != null) return union(e);
        Map<String, Member> members = members(type);
        Map<String, Object> properties = new LinkedHashMap<>();
        List<Object> required = new ArrayList<>();
        Map<String, Object> additional = null;
        NamingStrategy naming = naming(e, global);
        Javadoc own = Javadoc.parse(e.getKind() == ElementKind.RECORD ? docs.doc(e) : null);
        for (var entry : members.entrySet()) {
            Member member = entry.getValue();
            if (member.ignored || member.type == null) continue;
            if (member.value != null) return of(member.type);   // @JsonAsValue: the object is that one value
            if (member.extras) {
                additional = of(argumentOf(member.type, "java.util.Map", 1));
                continue;
            }
            if (member.unwrapped != null) {
                flatten(member, properties, required);
                continue;
            }
            String name = member.name != null ? member.name : naming.translate(entry.getKey());
            Map<String, Object> schema = of(member.type);
            constrain(schema, member.annotations);
            boolean optional = member.type instanceof DeclaredType d && d.asElement().toString().equals("java.util.Optional")
                    || member.annotations.stream().anyMatch(a -> a.getAnnotationType().asElement().getSimpleName().contentEquals("Nullable"));
            // beside a $ref nothing else is read by older tools: wrap it to say more
            if (schema.containsKey("$ref")) schema = map("allOf", List.of(schema));
            for (Element element : member.elements) describe(schema, element);
            String param = own.params().get(entry.getKey());
            if (param != null) {
                if (schema.containsKey("description")) graph.error(e, "the description of " + entry.getKey() + " is written twice");
                schema.put("description", param);
            }
            for (Element element : member.elements) {
                AnnotationMirror example = find(element.getAnnotationMirrors(), "io.github.b077as.summer.openapi.Example");
                if (example != null) schema.put("example", typed((String) attribute(example, "value", ""), of(member.type)));
            }
            if (member.access.equals("READ_ONLY")) schema.put("readOnly", true);
            if (member.access.equals("WRITE_ONLY")) schema.put("writeOnly", true);
            properties.put(name, optional ? nullable(schema) : schema);
            if (!optional) required.add(name);
        }
        Map<String, Object> schema = map("type", "object", "properties", properties);
        if (!required.isEmpty()) schema.put("required", required);
        if (additional != null) schema.put("additionalProperties", additional);
        describe(schema, e);
        return schema;
    }

    /** The same, or null: JSON has `"note": null` where an Optional is empty, and a client's types must say so. */
    private static Map<String, Object> nullable(Map<String, Object> schema) {
        if (schema.get("type") instanceof String type) {
            schema.put("type", List.of(type, "null"));
            return schema;
        }
        Object named = schema.get("allOf") instanceof List<?> parts && parts.size() == 1 ? parts.getFirst() : schema.get("$ref") == null ? null : map("$ref", schema.get("$ref"));
        if (named == null) return schema;   // it says nothing, so null fits already
        Map<String, Object> either = new LinkedHashMap<>(schema);
        either.remove("allOf");
        either.remove("$ref");
        either.put("anyOf", List.of(named, map("type", "null")));
        return either;
    }

    @SuppressWarnings("unchecked")
    private void flatten(Member member, Map<String, Object> properties, List<Object> required) {
        if (!(member.type instanceof DeclaredType d)) return;
        Map<String, Object> nested = object(d);
        String prefix = (String) attribute(member.unwrapped, "prefix", "");
        String suffix = (String) attribute(member.unwrapped, "suffix", "");
        if (nested.get("properties") instanceof Map<?, ?> inner) {
            inner.forEach((name, schema) -> properties.put(prefix + name + suffix, schema));
        }
        if (nested.get("required") instanceof List<?> names) for (Object name : names) required.add(prefix + name + suffix);
    }

    /** An example written as text, as the value its schema wants. */
    static Object typed(String text, Map<String, Object> schema) {
        try {
            if ("integer".equals(schema.get("type"))) return Long.parseLong(text);
            if ("number".equals(schema.get("type"))) return new java.math.BigDecimal(text);
        } catch (NumberFormatException e) {
            return text;
        }
        if ("boolean".equals(schema.get("type")) && (text.equals("true") || text.equals("false"))) return Boolean.valueOf(text);
        return text;
    }

    private static final class Member {
        TypeMirror type;
        String name;
        String access = "READ_WRITE";
        boolean ignored;
        boolean extras;
        Element value;
        AnnotationMirror unwrapped;
        final List<AnnotationMirror> annotations = new ArrayList<>();
        final List<Element> elements = new ArrayList<>();
    }

    private static Member member(Map<String, Member> members, String name) { return members.computeIfAbsent(name, n -> new Member()); }

    private void annotate(Member member, Element element, List<? extends AnnotationMirror> annotations) {
        member.annotations.addAll(annotations);
        if (find(annotations, JSON + "JsonIgnore") != null) member.ignored = true;
        if (find(annotations, JSON + "JsonExtras") != null) member.extras = true;
        if (find(annotations, JSON + "JsonAsValue") != null) member.value = element;
        AnnotationMirror unwrapped = find(annotations, JSON + "JsonUnwrapped");
        if (unwrapped != null) member.unwrapped = unwrapped;
        AnnotationMirror property = find(annotations, JSON + "JsonProperty");
        if (property != null) {
            String named = (String) attribute(property, "value", "");
            if (!named.isEmpty()) member.name = named;
            if (attribute(property, "access", null) instanceof VariableElement access) member.access = access.getSimpleName().toString();
        }
    }

    /** Fields, record components, getters and annotated methods, merged by Java name, superclasses first. */
    private Map<String, Member> members(DeclaredType type) {
        Map<String, Member> members = new LinkedHashMap<>();
        TypeElement e = (TypeElement) type.asElement();
        List<TypeElement> chain = new ArrayList<>();
        for (TypeElement c = e; c != null && !c.getQualifiedName().toString().startsWith("java."); ) {
            chain.addFirst(c);
            c = c.getSuperclass() instanceof DeclaredType d ? (TypeElement) d.asElement() : null;
        }
        for (TypeElement c : chain) {
            for (VariableElement field : ElementFilter.fieldsIn(c.getEnclosedElements())) {
                if (field.getModifiers().contains(Modifier.STATIC) || field.getModifiers().contains(Modifier.TRANSIENT)) continue;
                Member member = member(members, field.getSimpleName().toString());
                member.type = c.equals(e) ? graph.types.asMemberOf(type, field) : field.asType();
                // the constraints inside type arguments are on the declaration
                if (field.asType().getKind() != TypeKind.TYPEVAR && !(field.asType() instanceof DeclaredType d && hasVariable(d))) {
                    member.type = field.asType();
                }
                member.elements.add(field);
                annotate(member, field, field.getAnnotationMirrors());
                annotate(member, field, field.asType().getAnnotationMirrors());
            }
        }
        boolean record = e.getKind() == ElementKind.RECORD;
        if (record) {
            for (var component : e.getRecordComponents()) {
                Member member = member(members, component.getSimpleName().toString());
                member.elements.add(component);
                annotate(member, component, component.getAnnotationMirrors());
                annotate(member, component, component.getAccessor().getAnnotationMirrors());
            }
        }
        List<TypeElement> all = new ArrayList<>(chain);
        for (int i = 0; i < all.size(); i++) {
            for (TypeMirror parent : all.get(i).getInterfaces()) {
                TypeElement p = (TypeElement) ((DeclaredType) parent).asElement();
                if (!p.getQualifiedName().toString().startsWith("java.") && !all.contains(p)) all.add(p);
            }
        }
        for (TypeElement c : all) {
            for (ExecutableElement method : ElementFilter.methodsIn(c.getEnclosedElements())) {
                if (method.getModifiers().contains(Modifier.STATIC) || !method.getParameters().isEmpty()
                        || method.getReturnType().getKind() == TypeKind.VOID) continue;
                String name = method.getSimpleName().toString();
                boolean get = name.length() > 3 && name.startsWith("get") && !name.equals("getClass");
                boolean is = name.length() > 2 && name.startsWith("is")
                        && (method.getReturnType().getKind() == TypeKind.BOOLEAN);
                String logical = members.containsKey(name) ? name
                        : get ? Character.toLowerCase(name.charAt(3)) + name.substring(4)
                        : is ? Character.toLowerCase(name.charAt(2)) + name.substring(3) : name;
                boolean annotated = method.getAnnotationMirrors().stream()
                        .anyMatch(a -> a.getAnnotationType().toString().startsWith(JSON));
                boolean getter = !record && method.getModifiers().contains(Modifier.PUBLIC) && (get || is);
                if (!annotated && !getter) continue;
                Member member = member(members, logical);
                if (member.type == null) member.type = method.getReturnType();
                annotate(member, method, method.getAnnotationMirrors());
            }
        }
        return members;
    }

    private static boolean hasVariable(DeclaredType t) {
        return t.getTypeArguments().stream().anyMatch(a -> a instanceof TypeVariable || a instanceof DeclaredType d && hasVariable(d));
    }

    private Map<String, Object> union(TypeElement base) {
        AnnotationMirror discriminator = find(base.getAnnotationMirrors(), JSON + "JsonDiscriminator");
        String property = (String) attribute(discriminator, "value", "type");
        String content = (String) attribute(discriminator, "content", "");
        Object strategy = attribute(discriminator, "names", null);
        NamingStrategy naming = strategy == null ? NamingStrategy.AS_IS
                : NamingStrategy.valueOf(((VariableElement) strategy).getSimpleName().toString());
        Map<TypeElement, String> subtypes = new LinkedHashMap<>();
        subtypes(base, subtypes);
        List<Object> options = new ArrayList<>();
        for (var entry : subtypes.entrySet()) {
            TypeElement sub = entry.getKey();
            String named = entry.getValue();
            if (named.isEmpty()) {
                AnnotationMirror typeName = find(sub.getAnnotationMirrors(), JSON + "JsonTypeName");
                named = (String) attribute(typeName, "value", "");
            }
            if (named.isEmpty()) named = naming.translate(sub.getSimpleName().toString());
            Map<String, Object> body = of(graph.types.erasure(sub.asType()));
            Map<String, Object> tag = map("type", "object", "properties", map(property, map("type", "string", "enum", List.of(named))),
                    "required", List.of(property));
            if (content.isEmpty()) {
                options.add(map("allOf", List.of(tag, body)));
            } else {
                Map<String, Object> envelope = map("type", "object", "properties",
                        map(property, map("type", "string", "enum", List.of(named)), content, body), "required", List.of(property, content));
                options.add(envelope);
            }
        }
        Map<String, Object> schema = map("oneOf", options);
        describe(schema, base);
        return schema;
    }

    /** What json77 may make of a sealed type or one with {@code @JsonSubTypes}; empty for any other. */
    static java.util.Set<TypeElement> subtypes(TypeElement base) {
        Map<TypeElement, String> out = new LinkedHashMap<>();
        subtypes(base, out);
        return out.keySet();
    }

    private static void subtypes(TypeElement base, Map<TypeElement, String> into) {
        AnnotationMirror listed = find(base.getAnnotationMirrors(), JSON + "JsonSubTypes");
        if (listed != null && attribute(listed, "value", null) instanceof List<?> types) {
            for (Object item : types) {
                AnnotationMirror type = (AnnotationMirror) ((AnnotationValue) item).getValue();
                TypeMirror value = (TypeMirror) attribute(type, "value", null);
                if (value instanceof DeclaredType d) into.put((TypeElement) d.asElement(), (String) attribute(type, "name", ""));
            }
            return;
        }
        for (TypeMirror permitted : base.getPermittedSubclasses()) {
            TypeElement sub = (TypeElement) ((DeclaredType) permitted).asElement();
            if (sub.getModifiers().contains(Modifier.SEALED)) subtypes(sub, into);
            else into.put(sub, "");
        }
    }
}
