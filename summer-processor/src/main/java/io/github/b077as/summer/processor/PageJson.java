package io.github.b077as.summer.processor;

import io.github.b077as.summer.processor.PageExpression.Value;
import io.github.b077as.summer.processor.PageParser.Problem;
import io.github.b077as.summer.processor.PageScript.Sample;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Writes the statements that send one value to a script. What is sent is decided here, at build time, from the type and the
 * sample: fields the application did not ask for, and fields hidden from JSON, are never written.
 */
final class PageJson {
    private static final String RT = PageExpression.RT;

    private final ProcessingEnvironment env;
    private final PageExpression expressions;
    private final int[] names;
    private final Consumer<String> statement;
    private final Consumer<String> literal;
    private final String template;
    private final int line;
    private final List<String> open = new ArrayList<>();

    PageJson(ProcessingEnvironment env, PageExpression expressions, int[] names, Consumer<String> statement,
             Consumer<String> literal, String template, int line) {
        this.env = env;
        this.expressions = expressions;
        this.names = names;
        this.statement = statement;
        this.literal = literal;
        this.template = template;
        this.line = line;
    }

    private Problem problem(String path, String why) { return new Problem(template, line, "// @page: " + path + " " + why); }

    void write(Value v, Sample sample, String path) {
        TypeMirror type = v.type();
        TypeElement element = type instanceof DeclaredType d ? (TypeElement) d.asElement() : null;
        String name = element == null ? "" : element.getQualifiedName().toString();

        if (expressions.isBoolean(type)) {
            expect(sample, path, "true or false", Sample.Bool.class);
            statement.accept("h.jsValue(" + v.code() + ");");
        } else if (expressions.isNumber(type)) {
            // a text sample asks for text: JavaScript numbers lose digits above 2^53
            if (sample instanceof Sample.Text) statement.accept("h.jsText(" + v.code() + ");");
            else {
                expect(sample, path, "a number", Sample.Numeric.class);
                statement.accept("h.jsValue(" + v.code() + ");");
            }
        } else if (name.equals("java.lang.String") || name.equals("java.lang.Character") || name.startsWith("java.time.")
                || name.equals("java.util.UUID") || name.equals("java.net.URI") || element != null && element.getKind() == ElementKind.ENUM) {
            expect(sample, path, "text", Sample.Text.class);
            statement.accept("h.jsText(" + v.code() + ");");
        } else if (type instanceof ArrayType || element != null && expressions.assignable(type, "java.lang.Iterable")) {
            list(v, sample, path);
        } else if (element != null && expressions.assignable(type, "java.util.Map")) {
            map(v, (DeclaredType) type, sample, path);
        } else if (element != null && element.getKind() == ElementKind.RECORD) {
            record(v, (DeclaredType) type, element, sample, path);
        } else {
            throw problem(path, "is a " + (element == null ? type : element.getSimpleName())
                    + ": only values, lists, maps and records are sent; make a record with what the page needs");
        }
    }

    private void expect(Sample sample, String path, String kind, Class<? extends Sample> wanted) {
        if (!(sample instanceof Sample.Anything) && !wanted.isInstance(sample)) {
            throw problem(path, "is " + kind + ", and the sample is not");
        }
    }

    private void list(Value v, Sample sample, String path) {
        Sample element = switch (sample) {
            case Sample.Items items -> items.element();
            case Sample.Anything any -> any;
            default -> throw problem(path, "is a list: the sample is [ ... ]");
        };
        Value item;
        try {
            item = expressions.unwrapped("e" + names[0]++, expressions.elementOf(v.type()));
        } catch (IllegalArgumentException x) {
            throw problem(path, "cannot be sent: " + x.getMessage());
        }
        int n = names[0]++;
        literal.accept("[");
        statement.accept("{");
        statement.accept("boolean f" + n + " = false;");
        statement.accept("var a" + n + " = " + v.code() + ";");      // as in PageCompiler.each
        statement.accept("for (var r" + n + " : " + RT + ".each(a" + n + ")) {");
        statement.accept("if (f" + n + ") h.raw(\",\");");
        statement.accept("f" + n + " = true;");
        String local = "l" + n;
        statement.accept("var " + local + " = " + (item.code().startsWith("e") ? "r" + n : RT + ".opt(r" + n + ")") + ";");
        write(new Value(local, item.type()), element, path + "[]");
        statement.accept("}");
        statement.accept("}");
        literal.accept("]");
    }

    private void map(Value v, DeclaredType type, Sample sample, String path) {
        if (!(sample instanceof Sample.Anything) && !(sample instanceof Sample.Fields)) throw problem(path, "is a map: the sample is { ... }");
        TypeMirror key = expressions.argumentOf(type, "java.util.Map", 0);
        if (!expressions.is(key, "java.lang.String") && expressions.enumOf(key) == null) throw problem(path, "is a map whose keys are not text");
        TypeMirror value = expressions.argumentOf(type, "java.util.Map", 1);
        // the sample's keys are examples, not a choice: a map's keys are data
        Sample each = sample instanceof Sample.Fields f && !f.fields().isEmpty() ? f.fields().values().iterator().next() : new Sample.Anything();
        int n = names[0]++;
        statement.accept("if (" + v.code() + " == null) h.raw(\"null\"); else {");
        literal.accept("{");
        statement.accept("boolean f" + n + " = false;");
        statement.accept("for (var r" + n + " : " + v.code() + ".entrySet()) {");
        statement.accept("if (f" + n + ") h.raw(\",\");");
        statement.accept("f" + n + " = true;");
        statement.accept("h.jsKey(r" + n + ".getKey());");
        literal.accept(":");
        Value item = expressions.unwrapped("r" + n + ".getValue()", value);
        statement.accept("var l" + n + " = " + item.code() + ";");
        write(new Value("l" + n, item.type()), each, path + ".*");
        statement.accept("}");
        literal.accept("}");
        statement.accept("}");
    }

    private void record(Value v, DeclaredType type, TypeElement element, Sample sample, String path) {
        Map<String, Sample> wanted = switch (sample) {
            case Sample.Fields f -> f.fields();
            case Sample.Anything any -> Map.of();
            default -> throw problem(path, "is a record: the sample is { ... }");
        };
        Map<String, RecordComponentElement> components = new LinkedHashMap<>();
        for (RecordComponentElement c : element.getRecordComponents()) components.put(c.getSimpleName().toString(), c);
        List<String> send = new ArrayList<>(wanted.keySet());
        if (send.isEmpty()) {
            for (var c : components.values()) if (!hidden(element, c.getSimpleName().toString())) send.add(c.getSimpleName().toString());
        }
        String qualified = element.getQualifiedName().toString();
        if (open.contains(qualified)) throw problem(path, "holds itself: say in the sample which fields you want");
        boolean whole = wanted.isEmpty();
        if (whole) open.add(qualified);
        statement.accept("if (" + v.code() + " == null) h.raw(\"null\"); else {");
        String comma = "{";
        for (String name : send) {
            RecordComponentElement component = components.get(name);
            if (component == null) throw problem(path + "." + name, "does not exist in " + element.getSimpleName());
            if (hidden(element, name)) throw problem(path + "." + name, "is hidden from JSON and is never sent");
            String variable = "v" + names[0]++;
            Value member = expressions.member(type, name, null, variable);
            int n = names[0]++;
            literal.accept(comma + "\"" + name + "\":");
            statement.accept("{");
            statement.accept("var l" + n + " = " + RT + ".get(" + v.code() + ", " + variable + " -> " + member.code() + ");");
            write(new Value("l" + n, member.type()), wanted.getOrDefault(name, new Sample.Anything()), path + "." + name);
            statement.accept("}");
            comma = ",";
        }
        literal.accept(send.isEmpty() ? "{}" : "}");
        statement.accept("}");
        if (whole) open.removeLast();
    }

    /** {@code @JsonIgnore} or {@code @JsonSecret} on the component, or on the method in any interface or superclass. */
    private boolean hidden(TypeElement type, String name) {
        // password hashes never leave, whatever an annotation says
        if (name.equals("passwordHash")) return true;
        for (RecordComponentElement c : type.getRecordComponents()) {
            if (c.getSimpleName().contentEquals(name) && (marked(c) || marked(c.getAccessor()))) return true;
        }
        return hiddenIn(type.asType(), name);
    }

    /** The same for a path such as {@code user.pin}, whose types need not be records. */
    boolean secret(TypeMirror owner, String name) {
        if (!(owner instanceof DeclaredType d)) return name.equals("passwordHash");
        TypeElement type = (TypeElement) d.asElement();
        if (hidden(type, name)) return true;
        String capital = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (Element member : env.getElementUtils().getAllMembers(type)) {
            String called = member.getSimpleName().toString();
            boolean read = member instanceof ExecutableElement m && m.getParameters().isEmpty()
                    && (called.equals(name) || called.equals("get" + capital) || called.equals("is" + capital));
            if ((read || member.getKind() == ElementKind.FIELD && called.equals(name)) && marked(member)) return true;
        }
        return false;
    }

    private boolean hiddenIn(TypeMirror type, String name) {
        for (TypeMirror parent : env.getTypeUtils().directSupertypes(type)) {
            if (!(parent instanceof DeclaredType d)) continue;
            for (ExecutableElement m : ElementFilter.methodsIn(d.asElement().getEnclosedElements())) {
                if (m.getSimpleName().contentEquals(name) && m.getParameters().isEmpty() && marked(m)) return true;
            }
            if (hiddenIn(parent, name)) return true;
        }
        return false;
    }

    private static boolean marked(Element e) {
        if (e == null) return false;
        for (AnnotationMirror m : e.getAnnotationMirrors()) {
            String annotation = m.getAnnotationType().asElement().getSimpleName().toString();
            if (annotation.equals("JsonIgnore") || annotation.equals("JsonSecret")) return true;
        }
        return false;
    }
}
