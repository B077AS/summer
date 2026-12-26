package io.github.b077as.summer.processor;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.PrimitiveType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.TypeVariable;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Type-checks one template expression and turns it into Java. Every value is null-safe: a missing one makes the whole path
 * missing.
 */
final class PageExpression {
    static final String RT = "io.github.b077as.summer.pages.PageRuntime";
    private static final String AUTH = "io.github.b077as.summer.security.Auth";

    /**
     * A Java expression and its type, always boxed. {@code address} is what a component was given, if it was put together from
     * values, with each of them encoded: {@code code} is the text of it. Null for all others.
     */
    record Value(String code, TypeMirror type, String address) {
        Value(String code, TypeMirror type) { this(code, type, null); }
    }

    private static final Set<String> SINGLE = Set.of("java.lang.String", "java.lang.CharSequence", "java.lang.StringBuilder", "java.lang.Boolean",
            "java.lang.Character", "java.lang.Number", "java.lang.Byte", "java.lang.Short", "java.lang.Integer", "java.lang.Long", "java.lang.Float",
            "java.lang.Double", "java.lang.Enum", "java.lang.Comparable", "java.lang.Object", "java.util.UUID", "java.net.URI");

    private final Elements elements;
    private final Types types;
    private final Map<String, Value> scope;
    private final String source;
    private final String html;
    private final int[] names;
    private final List<String> tokens = new ArrayList<>();
    private int at;

    private PageMessages messages;
    private Map<String, TypeElement> everywhere = Map.of();
    private Runnable addressed = () -> { };
    private Map<String, String> closed = Map.of();

    /** Names that would be there if they could be read, and what to do about each. */
    PageExpression closed(Map<String, String> why) {
        this.closed = why;
        return this;
    }

    /** With what every page may show, and what to do when the expression writes a full address. */
    PageExpression everywhere(Map<String, TypeElement> data, Runnable url) {
        this.everywhere = data;
        this.addressed = url;
        return this;
    }

    /** With the application's messages, so that {@code msg('...')} can be checked. */
    PageExpression messages(PageMessages found) {
        this.messages = found;
        return this;
    }

    PageExpression(ProcessingEnvironment env, Map<String, Value> scope, String source, String html, int[] names) {
        this.elements = env.getElementUtils();
        this.types = env.getTypeUtils();
        this.scope = scope;
        this.source = source.strip();
        this.html = html;
        this.names = names;
        tokenize();
    }

    private IllegalArgumentException fail(String why) { return new IllegalArgumentException("{" + source + "}: " + why); }

    private void tokenize() {
        int i = 0;
        while (i < source.length()) {
            char c = source.charAt(i);
            int start = i;
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '\'' || c == '"') {
                i = source.indexOf(c, i + 1) + 1;
                if (i == 0) throw fail("text is never closed");
            } else if (Character.isDigit(c)) {
                while (i < source.length() && Character.isDigit(source.charAt(i))) i++;
                if (i + 1 < source.length() && source.charAt(i) == '.' && Character.isDigit(source.charAt(i + 1))) {
                    i++;
                    while (i < source.length() && Character.isDigit(source.charAt(i))) i++;
                }
            } else if (Character.isJavaIdentifierStart(c)) {
                while (i < source.length() && Character.isJavaIdentifierPart(source.charAt(i))) i++;
            } else if (i + 1 < source.length() && List.of("==", "!=", "<=", ">=").contains(source.substring(i, i + 2))) {
                i += 2;
            } else if ("<>+-*/%().,|:".indexOf(c) >= 0) {
                i++;
            } else {
                throw fail("unexpected " + c + (c == '?' ? ": a dot is already null-safe, and `or` gives a fallback"
                        : c == '!' ? ": write `not`" : c == '&' ? ": write `and`" : ""));
            }
            tokens.add(source.substring(start, i));
        }
    }

    private String peek() { return at < tokens.size() ? tokens.get(at) : ""; }

    private boolean eat(String token) {
        if (!peek().equals(token)) return false;
        at++;
        return true;
    }

    private void need(String token) {
        if (!eat(token)) throw fail("expected " + token);
    }

    private String next() {
        if (at >= tokens.size()) throw fail("unfinished");
        return tokens.get(at++);
    }

    /** The whole text as one value, filters included. */
    Value value() {
        Value v = or();
        while (eat("|")) v = filter(v, next());
        if (at < tokens.size()) throw fail("unexpected " + peek());
        return v;
    }

    /** The whole text as a yes-or-no question. */
    String condition() { return truth(value()); }

    String truth(Value v) { return isBoolean(v.type) ? "Boolean.TRUE.equals(" + v.code + ")" : RT + ".truthy(" + v.code + ")"; }

    private Value filter(Value v, String name) {
        String pattern = null;
        if (eat(":")) {
            String text = next();
            if (text.charAt(0) != '\'' && text.charAt(0) != '"') throw fail("a filter takes its pattern as text: " + name + ":'...'");
            pattern = WiringWriter.quote(text.substring(1, text.length() - 1));
        }
        String call = switch (name) {
            case "date", "time", "datetime", "number" -> RT + "." + name + "(" + html + ", " + v.code + ", " + pattern + ")";
            case "ago", "upper", "lower" -> {
                if (pattern != null) throw fail(name + " takes no pattern");
                printable(v);
                yield RT + "." + name + "(" + html + ", " + v.code + ")";
            }
            default -> throw fail("no filter called " + name + ": date, time, datetime, ago, number, upper, lower");
        };
        return new Value(call, type("java.lang.String"));
    }

    /**
     * One value, never a whole object with everything in it. A plain {@code Object}, which is also what {@code or} makes of
     * two unlike things, is looked at when the page is written.
     */
    static boolean single(TypeMirror t) {
        if (!(t instanceof DeclaredType d)) return false;
        String name = ((TypeElement) d.asElement()).getQualifiedName().toString();
        return SINGLE.contains(name) || name.startsWith("java.math.") || name.startsWith("java.time.") || d.asElement().getKind() == ElementKind.ENUM;
    }

    static String named(TypeMirror t) { return t instanceof DeclaredType d ? d.asElement().getSimpleName().toString() : t.toString(); }

    private Value printable(Value v) {
        if (!single(v.type)) throw fail("cannot print a " + named(v.type) + ": print one of its fields");
        return v;
    }

    private Value or() {
        Value left = and();
        while (eat("or")) {
            Value right = and();
            if (isBoolean(left.type) && isBoolean(right.type)) {
                left = bool("(" + truth(left) + " || " + truth(right) + ")");
            } else {
                TypeMirror result = types.isAssignable(right.type, left.type) ? left.type : type("java.lang.Object");
                String first = result == left.type ? left.code : "(Object) " + left.code;
                left = new Value(RT + ".or(" + first + ", () -> " + right.code + ")", result);
            }
        }
        return left;
    }

    private Value and() {
        Value left = not();
        while (eat("and")) left = bool("(" + truth(left) + " && " + truth(not()) + ")");
        return left;
    }

    private Value not() {
        if (eat("not")) return bool("!" + truth(not()));
        return comparison();
    }

    private Value comparison() {
        Value left = sum();
        String op = peek();
        String method = switch (op) {
            case "==", "!=" -> "eq";
            case "<" -> "lt";
            case "<=" -> "le";
            case ">" -> "gt";
            case ">=" -> "ge";
            default -> null;
        };
        if (method == null) return left;
        at++;
        TypeElement constants = enumOf(left.type);
        Value right = constants != null && !scope.containsKey(peek()) && isConstant(constants, peek()) ? constant(constants, next()) : sum();
        if (method.equals("eq")) {
            TypeElement a = enumOf(left.type), b = enumOf(right.type);
            if (a != null && b == null || b != null && a == null) {
                TypeElement e = a != null ? a : b;
                throw fail("compares " + e.getSimpleName() + " with something else: write one of its constants, without quotes");
            }
        } else if (!comparable(left.type) || !comparable(right.type) || isNumber(left.type) != isNumber(right.type)
                || !isNumber(left.type) && !related(left.type, right.type)) {
            throw fail(op + " needs two numbers, or two values of the same kind that have an order");
        }
        String code = RT + "." + method + "((Object) " + left.code + ", (Object) " + right.code + ")";
        return bool(op.equals("!=") ? "!" + code : code);
    }

    private Value sum() {
        Value left = product();
        while (peek().equals("+") || peek().equals("-")) left = arithmetic(next().charAt(0), left, product());
        return left;
    }

    private Value product() {
        Value left = unary();
        while (peek().equals("*") || peek().equals("/") || peek().equals("%")) left = arithmetic(next().charAt(0), left, unary());
        return left;
    }

    private Value arithmetic(char op, Value a, Value b) {
        if (op == '+' && (is(a.type, "java.lang.String") || is(b.type, "java.lang.String"))) {
            return new Value("(" + RT + ".str(" + printable(a).code + ") + " + RT + ".str(" + printable(b).code + "))", type("java.lang.String"));
        }
        if (!isNumber(a.type) || !isNumber(b.type)) throw fail(op + " needs numbers");
        String kind = isBig(a.type) || isBig(b.type) ? "decimals" : isWhole(a.type) && isWhole(b.type) ? "longs" : "doubles";
        String result = kind.equals("decimals") ? "java.math.BigDecimal" : kind.equals("longs") ? "java.lang.Long" : "java.lang.Double";
        return new Value(RT + "." + kind + "('" + op + "', " + a.code + ", " + b.code + ")", type(result));
    }

    private Value unary() {
        if (eat("-")) return arithmetic('-', new Value("0L", type("java.lang.Long")), unary());
        return path();
    }

    private Value path() {
        Value v = primary();
        while (eat(".")) {
            String name = next();
            List<Value> arguments = peek().equals("(") ? arguments() : null;
            String variable = "v" + names[0]++;
            Value member = member(v.type, name, arguments, variable);
            v = new Value(RT + ".get(" + v.code + ", " + variable + " -> " + member.code + ")", member.type);
        }
        return v;
    }

    private List<Value> arguments() {
        need("(");
        List<Value> out = new ArrayList<>();
        while (!eat(")")) {
            Value argument = or();
            while (eat("|")) argument = filter(argument, next());
            out.add(argument);
            if (!eat(",")) {
                need(")");
                break;
            }
        }
        return out;
    }

    private Value primary() {
        String token = next();
        char c = token.charAt(0);
        if (c == '(') {
            Value inner = or();
            need(")");
            return new Value("(" + inner.code + ")", inner.type);
        }
        if (c == '\'' || c == '"') return new Value(WiringWriter.quote(token.substring(1, token.length() - 1)), type("java.lang.String"));
        if (Character.isDigit(c)) {
            return token.indexOf('.') < 0 ? new Value("Long.valueOf(" + token + "L)", type("java.lang.Long"))
                    : new Value("Double.valueOf(" + token + ")", type("java.lang.Double"));
        }
        if (!Character.isJavaIdentifierStart(c)) throw fail("unexpected " + token);
        if (token.equals("true") || token.equals("false")) return bool("Boolean.valueOf(" + token + ")");
        Value known = scope.get(token);
        if (known != null) return known;
        if (everywhere.containsKey(token)) return everywhere(token);
        if (token.equals("can") || token.equals("is")) {
            security(token + "()");
            List<Value> a = arguments();
            if (a.size() != 1 || !is(a.getFirst().type, "java.lang.String")) throw fail(token + " takes one name: " + token + "('...')");
            return bool("Boolean.valueOf(" + AUTH + "." + token + "(" + a.getFirst().code + "))");
        }
        if (token.equals("user")) {
            security("user");
            return new Value(AUTH + ".userOrNull()", type("io.github.b077as.summer.security.User"));
        }
        if (token.equals("msg") && peek().equals("(")) return message(arguments());
        if (token.equals("once") && peek().equals("(")) {
            List<Value> a = arguments();
            if (a.size() != 1 || !is(a.getFirst().type, "java.lang.String")) throw fail("once takes the name given to Redirect.once: once('saved')");
            return new Value(html + ".once(" + a.getFirst().code + ")", type("java.lang.String"));
        }
        if (token.equals("lang") && peek().equals("(")) {
            if (!arguments().isEmpty()) throw fail("lang() takes nothing");
            return new Value(html + ".language()", type("java.lang.String"));
        }
        if (token.equals("url") && peek().equals("(")) {
            boolean written = at + 1 < tokens.size() && "'\"".indexOf(tokens.get(at + 1).charAt(0)) >= 0;
            if (written && !tokens.get(at + 1).startsWith("/", 1)) throw fail("url() takes a path of this site: url('/docs')");
            List<Value> a = arguments();
            if (a.size() != 1 || !is(a.getFirst().type, "java.lang.String")) throw fail("url() takes a path of this site: url('/docs')");
            addressed.run();
            return new Value(html + ".url(" + a.getFirst().code + ")", type("java.lang.String"));
        }
        if (token.equals("error") && peek().equals("(")) {
            List<Value> a = arguments();
            if (a.size() != 2 || !assignable(a.getFirst().type, "io.github.b077as.summer.web.Input") || !is(a.get(1).type, "java.lang.String")) {
                throw fail("write error(form, 'field'), where form is an Input");
            }
            return new Value(html + ".error(" + a.getFirst().code + ", " + a.get(1).code + ")", type("java.lang.String"));
        }
        if (token.equals("null")) throw fail("there is no null: {x} alone means it is there, {not x} that it is not");
        if (closed.containsKey(token)) throw fail(closed.get(token));
        List<String> all = new ArrayList<>(scope.keySet());
        all.addAll(everywhere.keySet());
        throw fail("unknown name " + token + "; known here: " + String.join(", ", all));
    }

    Value everywhere(String name) {
        TypeElement type = everywhere.get(name);
        return new Value(html + ".data(" + type.getQualifiedName() + ".class)", type.asType());
    }

    private Value message(List<Value> a) {
        if (a.isEmpty() || !is(a.getFirst().type, "java.lang.String")) throw fail("write msg('key') or msg('key', value, ...)");
        if (messages == null || messages.keys().isEmpty()) throw fail("there is no src/main/resources/messages.properties");
        String key = a.getFirst().code;
        // a key written out is checked now; one that is put together cannot be
        if (key.length() > 1 && key.startsWith("\"") && key.endsWith("\"") && key.indexOf('"', 1) == key.length() - 1) {
            messages.used(key.substring(1, key.length() - 1), this::fail);
        }
        StringJoiner values = new StringJoiner(", ", ", new Object[] {", "}");
        for (Value v : a.subList(1, a.size())) values.add(printable(v).code);
        return new Value(html + ".message(" + key + values + ")", type("java.lang.String"));
    }

    private void security(String what) {
        if (elements.getTypeElement(AUTH) == null) throw fail(what + " needs summer-security");
    }

    /** {@code name} or {@code name(args)} on a value of this type, read from {@code variable}. */
    Value member(TypeMirror owner, String name, List<Value> arguments, String variable) {
        TypeMirror target = unwrapWildcard(owner);
        if (target instanceof ArrayType && name.equals("length") && arguments == null) return new Value(variable + ".length", type("java.lang.Integer"));
        if (target instanceof TypeVariable v) target = v.getUpperBound();
        if (!(target instanceof DeclaredType declared)) throw fail("there is no " + name + " on " + target);
        TypeElement element = (TypeElement) declared.asElement();
        if (arguments == null && assignable(declared, "java.util.Map")) {
            TypeMirror value = argumentOf(declared, "java.util.Map", 1);
            return new Value(variable + ".get(" + WiringWriter.quote(name) + ")", value);
        }
        int count = arguments == null ? 0 : arguments.size();
        ExecutableElement method = null;
        List<String> candidates = arguments == null
                ? List.of(name, "get" + capital(name), "is" + capital(name)) : List.of(name);
        for (String candidate : candidates) {
            for (ExecutableElement m : ElementFilter.methodsIn(elements.getAllMembers(element))) {
                if (m.getSimpleName().contentEquals(candidate) && m.getParameters().size() == count && visible(m)
                        && m.getReturnType().getKind() != TypeKind.VOID) {
                    method = m;
                    break;
                }
            }
            if (method != null) break;
        }
        if (method == null) {
            if (arguments == null) {
                for (VariableElement field : ElementFilter.fieldsIn(elements.getAllMembers(element))) {
                    if (field.getSimpleName().contentEquals(name) && field.getModifiers().contains(Modifier.PUBLIC)) {
                        return unwrapped(variable + "." + name, types.asMemberOf(declared, field));
                    }
                }
            }
            throw fail(element.getSimpleName() + " has no " + name + (arguments == null ? "" : "() that takes " + count)
                    + known(element));
        }
        if (method.getSimpleName().contentEquals("getClass")) throw fail("getClass is not available in a template");
        TypeMirror returns = ((ExecutableType) types.asMemberOf(declared, method)).getReturnType();
        StringJoiner passed = new StringJoiner(", ", "(", ")");
        if (arguments != null) arguments.forEach(a -> passed.add(a.code));
        return unwrapped(variable + "." + method.getSimpleName() + passed, returns);
    }

    private String known(TypeElement element) {
        if (element.getKind() != ElementKind.RECORD) return "";
        StringJoiner out = new StringJoiner(", ", "; it has: ", "");
        for (RecordComponentElement c : element.getRecordComponents()) out.add(c.getSimpleName());
        return out.toString();
    }

    private boolean visible(Element member) {
        return member.getModifiers().contains(Modifier.PUBLIC) && !member.getModifiers().contains(Modifier.STATIC);
    }

    /** Optional is just a value that may be missing; a primitive is boxed. */
    Value unwrapped(String code, TypeMirror type) {
        TypeMirror t = unwrapWildcard(type);
        if (t instanceof PrimitiveType p) return new Value(code, types.boxedClass(p).asType());
        if (t instanceof DeclaredType d) {
            String name = ((TypeElement) d.asElement()).getQualifiedName().toString();
            if (name.equals("java.util.Optional")) return new Value(RT + ".opt(" + code + ")", unwrapWildcard(d.getTypeArguments().getFirst()));
            if (name.equals("java.util.OptionalInt") || name.equals("java.util.OptionalLong") || name.equals("java.util.OptionalDouble")) {
                throw fail("use Optional<Integer>, Optional<Long> or Optional<Double>");
            }
        }
        return new Value(code, t);
    }

    private TypeMirror unwrapWildcard(TypeMirror t) {
        if (t instanceof WildcardType w) return w.getExtendsBound() != null ? w.getExtendsBound() : type("java.lang.Object");
        return t;
    }

    /** The element type of what {@code sm-each} walks over. */
    TypeMirror elementOf(TypeMirror type) {
        TypeMirror t = unwrapWildcard(type);
        if (t instanceof ArrayType a) {
            if (a.getComponentType().getKind().isPrimitive()) throw fail("sm-each does not walk an array of primitives: use a List");
            return a.getComponentType();
        }
        if (t instanceof DeclaredType d && assignable(d, "java.lang.Iterable")) return argumentOf(d, "java.lang.Iterable", 0);
        if (t instanceof DeclaredType d && assignable(d, "io.github.b077as.summer.core.Page")) {
            return argumentOf(d, "io.github.b077as.summer.core.Page", 0);
        }
        throw fail("sm-each needs a list, an array or a Page");
    }

    /** What the named supertype of {@code type} was given as its type argument. */
    TypeMirror argumentOf(DeclaredType type, String supertype, int index) {
        TypeElement element = (TypeElement) type.asElement();
        if (element.getQualifiedName().contentEquals(supertype)) {
            return index < type.getTypeArguments().size() ? unwrapWildcard(type.getTypeArguments().get(index)) : this.type("java.lang.Object");
        }
        for (TypeMirror parent : types.directSupertypes(type)) {
            if (parent instanceof DeclaredType p && assignable(p, supertype)) return argumentOf(p, supertype, index);
        }
        return this.type("java.lang.Object");
    }

    boolean assignable(TypeMirror type, String to) {
        TypeElement wanted = elements.getTypeElement(to);
        return wanted != null && types.isAssignable(types.erasure(type), types.erasure(wanted.asType()));
    }

    TypeElement enumOf(TypeMirror t) {
        return t instanceof DeclaredType d && d.asElement().getKind() == ElementKind.ENUM ? (TypeElement) d.asElement() : null;
    }

    boolean isConstant(TypeElement type, String name) {
        return type.getEnclosedElements().stream().anyMatch(e -> e.getKind() == ElementKind.ENUM_CONSTANT && e.getSimpleName().contentEquals(name));
    }

    Value constant(TypeElement type, String name) { return new Value(type.getQualifiedName() + "." + name, type.asType()); }

    boolean is(TypeMirror t, String name) {
        return t instanceof DeclaredType d && ((TypeElement) d.asElement()).getQualifiedName().contentEquals(name);
    }

    boolean isBoolean(TypeMirror t) { return is(t, "java.lang.Boolean") || t.getKind() == TypeKind.BOOLEAN; }

    boolean isNumber(TypeMirror t) { return t instanceof DeclaredType && assignable(t, "java.lang.Number"); }

    private boolean isBig(TypeMirror t) { return is(t, "java.math.BigDecimal") || is(t, "java.math.BigInteger"); }

    private boolean isWhole(TypeMirror t) {
        return is(t, "java.lang.Long") || is(t, "java.lang.Integer") || is(t, "java.lang.Short") || is(t, "java.lang.Byte");
    }

    private boolean comparable(TypeMirror t) { return isNumber(t) || assignable(t, "java.lang.Comparable"); }

    /** A date and a text both have an order, but not one with the other. */
    private boolean related(TypeMirror a, TypeMirror b) {
        TypeMirror x = types.erasure(a), y = types.erasure(b);
        return types.isAssignable(x, y) || types.isAssignable(y, x);
    }

    private Value bool(String code) { return new Value(code, type("java.lang.Boolean")); }

    TypeMirror type(String name) { return elements.getTypeElement(name).asType(); }

    private static String capital(String name) { return Character.toUpperCase(name.charAt(0)) + name.substring(1); }
}
