package io.github.b077as.summer.processor;

import com.sun.source.tree.ImportTree;
import com.sun.source.util.TreePath;
import com.sun.source.util.Trees;
import io.github.b077as.json.Json77;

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
import javax.tools.StandardLocation;
import io.github.b077as.json.bind.NamingStrategy;
import java.io.IOException;
import java.io.Reader;
import java.util.Properties;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static io.github.b077as.summer.processor.Schemas.map;

/**
 * The OpenAPI description of an application: its routes as {@link Routes} bound them, and what was written about them in
 * Javadoc, in {@code api-docs/} files and in {@code @DocsFor} types. Each thing is written in one place; twice does not build.
 */
final class ApiSpec {
    static final String PACKAGE = "io.github.b077as.summer.openapi.";
    private static final Pattern STATUS_FIRST = Pattern.compile("([1-5]\\d\\d)\\b[\\s:,-]*(.*)", Pattern.DOTALL);
    private static final Pattern EXAMPLE_FILE = Pattern.compile("([A-Za-z0-9_$]+)\\.([A-Za-z0-9_$]+)\\.(request|[1-5]\\d\\d)\\.json");
    private static final Pattern TEXT_FILE = Pattern.compile("([A-Za-z0-9_$]+)(?:\\.([A-Za-z0-9_$]+))?\\.md");
    private static final Map<Integer, String> REASONS = Map.ofEntries(Map.entry(200, "OK"), Map.entry(201, "Created"),
            Map.entry(202, "Accepted"), Map.entry(204, "No content"), Map.entry(400, "Bad request"), Map.entry(401, "Unauthorized"),
            Map.entry(402, "Payment required"), Map.entry(403, "Forbidden"), Map.entry(404, "Not found"), Map.entry(409, "Conflict"),
            Map.entry(410, "Gone"), Map.entry(412, "Precondition failed"), Map.entry(422, "Unprocessable content"),
            Map.entry(429, "Too many requests"), Map.entry(500, "Internal server error"), Map.entry(502, "Bad gateway"),
            Map.entry(503, "Service unavailable"), Map.entry(504, "Gateway timeout"));

    /** What has been written about one route or controller, and where. */
    private final class Texts {
        final String what;
        final Map<String, Object> values = new LinkedHashMap<>();
        final Map<String, String> sources = new LinkedHashMap<>();

        Texts(String what) { this.what = what; }

        void put(String slot, Object value, String source, Element at) {
            if (value == null || value.equals("")) return;
            String other = sources.putIfAbsent(slot, source);
            if (other != null) {
                graph.error(at, "the " + slot.replace(':', ' ') + " of " + what + " is written twice: in " + other + " and in " + source + ". Keep one");
                return;
            }
            values.put(slot, value);
        }

        String text(String slot) { return (String) values.get(slot); }
    }

    private record Failure(TypeElement type, int status, String when) { }

    private final ProcessingEnvironment env;
    private final Graph graph;
    private final Routes routes;
    private final DocStore docs;
    private final Path output;
    private final Schemas schemas;
    private final Map<ExecutableElement, Texts> texts = new LinkedHashMap<>();
    private final Map<TypeElement, Texts> controllers = new LinkedHashMap<>();
    /** Errors named in a {@code throws} clause, or in text. */
    private final Map<ExecutableElement, Set<TypeElement>> declared = new LinkedHashMap<>();

    ApiSpec(ProcessingEnvironment env, Graph graph, Routes routes, DocStore docs, Path output) {
        this.env = env;
        this.graph = graph;
        this.routes = routes;
        this.docs = docs;
        this.output = output;
        this.schemas = new Schemas(graph, docs, naming(output));
    }

    /**
     * {@code json77.naming} as {@code application.properties} has it. A profile or an environment variable is not known
     * here.
     */
    private static NamingStrategy naming(Path output) {
        Path file = output.resolve("application.properties");
        if (!Files.isRegularFile(file)) return NamingStrategy.AS_IS;
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Properties p = new Properties();
            p.load(r);
            String name = p.getProperty("json77.naming", "").strip().replace('-', '_').toUpperCase(java.util.Locale.ROOT);
            for (NamingStrategy each : NamingStrategy.values()) if (each.name().equals(name)) return each;
        } catch (IOException | IllegalArgumentException unreadable) {
            // the application will say what is wrong with it when it starts
        }
        return NamingStrategy.AS_IS;
    }

    private static AnnotationMirror annotation(Element e, String qualified) {
        for (AnnotationMirror m : e.getAnnotationMirrors()) {
            if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(qualified)) return m;
        }
        return null;
    }

    private static String string(AnnotationMirror m, String name) { return (String) Schemas.attribute(m, name, ""); }

    /** Writes {@code META-INF/summer/openapi/<wiring>.json}; false after reporting what is wrong. */
    void write(String wiring, Collection<TypeElement> found) throws IOException {
        List<Routes.Described> described = routes.described.stream().filter(r -> !hidden(r)).toList();
        for (Routes.Described route : described) collect(route);
        for (TypeElement type : found) if (annotation(type, PACKAGE + "DocsFor") != null) companion(type, described);
        Map<String, Object> paths = new TreeMap<>();
        Map<ExecutableElement, Map<String, Object>> operations = new LinkedHashMap<>();
        Set<String> ids = new LinkedHashSet<>();
        // names that several methods have: all of those get the controller's, so that a new one renames none of the others
        Set<String> names = new LinkedHashSet<>();
        Set<String> twice = described.stream().map(r -> r.method().getSimpleName().toString()).filter(n -> !names.add(n)).collect(java.util.stream.Collectors.toSet());
        Map<String, String> templates = new LinkedHashMap<>();   // a path without its names -> as first written
        for (Routes.Described route : described) {
            Map<String, Object> operation = operation(route, ids, twice);
            operations.put(route.method(), operation);
            String template = templates.computeIfAbsent(VARIABLE.matcher(route.path()).replaceAll("{}"), shape -> route.path());
            if (!template.equals(route.path())) rename(operation, route.path(), template);
            @SuppressWarnings("unchecked")
            Map<String, Object> path = (Map<String, Object>) paths.computeIfAbsent(template, p -> new LinkedHashMap<String, Object>());
            path.put(route.verb().toLowerCase(java.util.Locale.ROOT), operation);
        }
        files(described, operations);
        if (graph.failed()) return;

        Map<String, Object> all = map("openapi", "3.1.0", "info", info(), "paths", paths);
        List<Object> tags = new ArrayList<>();
        controllers.forEach((type, text) -> {
            if (text.text("description") != null) tags.add(map("name", tag(type), "description", text.text("description")));
        });
        if (!tags.isEmpty()) all.put("tags", tags);
        Map<String, Object> components = map();
        Map<String, Object> named = new LinkedHashMap<>(schemas.components());
        named.put("Problem", problem());
        components.put("schemas", named);
        Map<String, Object> security = securitySchemes();
        if (!security.isEmpty()) components.put("securitySchemes", security);
        all.put("components", components);

        String description = Json77.builder().pretty().build().write(all);
        resource("META-INF/summer/openapi/" + wiring + ".json", description);
        // for review: where it is easy to find and to compare with the last one
        if (output.endsWith("classes")) Files.writeString(output.resolveSibling("openapi.json"), description, StandardCharsets.UTF_8);
        StringBuilder report = new StringBuilder("Where the text of each route comes from (anything not listed is inferred).\n");
        for (Routes.Described route : described) {
            report.append('\n').append(route.verb()).append(' ').append(route.path()).append('\n');
            texts.get(route.method()).sources.forEach((slot, source) -> report.append("  ").append(slot).append(": ").append(source).append('\n'));
        }
        resource("META-INF/summer/openapi/" + wiring + ".sources.txt", report.toString());
        resource("META-INF/native-image/summer/" + wiring + "-openapi/resource-config.json",
                "{\"resources\":{\"includes\":[{\"pattern\":\"META-INF/summer/openapi/.*\\\\.json\"},"
                        + "{\"pattern\":\"io/github/b077as/summer/openapi/ui/.*\"}]}}\n");
    }

    private void resource(String name, String content) throws IOException {
        try (Writer w = env.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", name, graph.app).openWriter()) {
            w.write(content);
        }
    }

    private boolean hidden(Routes.Described route) {
        return Routes.isMonitor(route.controller().typeElement) || annotation(route.method(), PACKAGE + "Hidden") != null
                || annotation(route.controller().typeElement, PACKAGE + "Hidden") != null;
    }

    private static String tag(TypeElement controller) {
        String name = controller.getSimpleName().toString();
        for (String ending : List.of("ApiController", "Controller", "Api")) {
            if (name.length() > ending.length() && name.endsWith(ending)) return name.substring(0, name.length() - ending.length());
        }
        return name;
    }

    private static String name(Routes.Described route) {
        return route.controller().typeElement.getSimpleName() + "." + route.method().getSimpleName();
    }

    // ------------------------------------------------------------------ the sources of text

    private void collect(Routes.Described route) {
        TypeElement controller = route.controller().typeElement;
        ExecutableElement method = route.method();
        controllers.computeIfAbsent(controller, type -> {
            Texts out = new Texts(type.getSimpleName().toString());
            typeText(out, type, type.getSimpleName().toString());
            return out;
        });
        Texts out = texts.computeIfAbsent(method, m -> new Texts(name(route)));
        Set<TypeElement> errors = declared.computeIfAbsent(method, m -> new LinkedHashSet<>());
        for (TypeMirror thrown : method.getThrownTypes()) {
            // checked exceptions such as IOException are part of the signature, not of the API
            if (thrown instanceof DeclaredType d && d.asElement() instanceof TypeElement e && status(e) != null) errors.add(e);
        }
        methodText(out, errors, method, method, "Javadoc", "annotations");
    }

    /** The comment and annotations of a controller, or of a {@code @DocsFor} type, about the controller as a whole. */
    private void typeText(Texts out, TypeElement type, String where) {
        Javadoc javadoc = Javadoc.parse(docs.doc(type));
        out.put("description", javadoc.text(), "the Javadoc of " + where, type);
        AnnotationMirror doc = annotation(type, PACKAGE + "Doc");
        if (doc != null) out.put("description", string(doc, "value"), "@Doc on " + where, type);
        for (Javadoc.Thrown thrown : javadoc.thrown()) {
            TypeElement error = resolve(thrown.type(), type, null);
            if (error != null) failure(out, error, 0, thrown.when(), "the Javadoc of " + where, type);
        }
        for (AnnotationMirror failure : failures(type)) annotated(out, failure, "@Failure on " + where, type);
    }

    /**
     * @param written the method that carries the text: the route, or its counterpart in a {@code @DocsFor} type
     * @param route   the route it is about; parameters are matched by position
     */
    private void methodText(Texts out, Set<TypeElement> errors, ExecutableElement written, ExecutableElement route,
                            String javadocName, String annotationName) {
        String where = written == route ? "" : " of " + written.getEnclosingElement().getSimpleName();
        String inJavadoc = javadocName + where;
        String inAnnotations = annotationName + where;
        Javadoc javadoc = Javadoc.parse(docs.doc(written));
        out.put("summary", javadoc.summary(), inJavadoc, written);
        out.put("description", javadoc.description(), inJavadoc, written);
        out.put("returns", javadoc.returns(), inJavadoc, written);
        javadoc.params().forEach((param, text) -> {
            int at = position(written, param);
            if (at < 0) graph.error(written, "@param " + param + ": there is no such parameter");
            else if (at < route.getParameters().size()) out.put("parameter:" + route.getParameters().get(at).getSimpleName(), text, inJavadoc, written);
        });
        for (Javadoc.Thrown thrown : javadoc.thrown()) {
            TypeElement error = resolve(thrown.type(), written, route);
            if (error == null) continue;
            failure(out, error, 0, thrown.when(), inJavadoc, written);
            errors.add(error);
        }
        AnnotationMirror doc = annotation(written, PACKAGE + "Doc");
        if (doc != null) {
            out.put("summary", string(doc, "value"), inAnnotations, written);
            out.put("description", string(doc, "description"), inAnnotations, written);
            out.put("produces", string(doc, "produces"), inAnnotations, written);
        }
        for (AnnotationMirror failure : failures(written)) {
            TypeElement error = annotated(out, failure, inAnnotations, written);
            if (error != null) errors.add(error);
        }
        for (int i = 0; i < written.getParameters().size() && i < route.getParameters().size(); i++) {
            VariableElement parameter = written.getParameters().get(i);
            String slot = route.getParameters().get(i).getSimpleName().toString();
            AnnotationMirror text = annotation(parameter, PACKAGE + "Doc");
            if (text != null) out.put("parameter:" + slot, string(text, "value"), inAnnotations, parameter);
            AnnotationMirror example = annotation(parameter, PACKAGE + "Example");
            if (example != null) out.put("sample:" + slot, string(example, "value"), inAnnotations, parameter);
        }
    }

    private static int position(ExecutableElement method, String parameter) {
        for (int i = 0; i < method.getParameters().size(); i++) {
            if (method.getParameters().get(i).getSimpleName().contentEquals(parameter)) return i;
        }
        return -1;
    }

    private static List<AnnotationMirror> failures(Element e) {
        List<AnnotationMirror> out = new ArrayList<>();
        AnnotationMirror one = annotation(e, PACKAGE + "Failure");
        if (one != null) out.add(one);
        AnnotationMirror several = annotation(e, PACKAGE + "Failures");
        if (several != null && Schemas.attribute(several, "value", null) instanceof List<?> list) {
            for (Object item : list) out.add((AnnotationMirror) ((AnnotationValue) item).getValue());
        }
        return out;
    }

    private TypeElement annotated(Texts out, AnnotationMirror failure, String source, Element at) {
        if (!(Schemas.attribute(failure, "value", null) instanceof DeclaredType d)) return null;
        TypeElement type = (TypeElement) d.asElement();
        failure(out, type, (Integer) Schemas.attribute(failure, "status", 0), string(failure, "when"), source, at);
        return type;
    }

    private void failure(Texts out, TypeElement type, int written, String when, String source, Element at) {
        Matcher m = STATUS_FIRST.matcher(when);
        if (m.matches()) {
            written = Integer.parseInt(m.group(1));
            when = m.group(2).strip();
        }
        Integer known = status(type);
        if (written != 0 && known != null) {
            graph.error(at, type.getSimpleName() + " answers " + known + " already: do not write the status " + written);
        }
        if (written == 0 && known == null) {
            graph.error(at, "what status does " + type.getSimpleName() + " answer with? Make it extend NotFound, Conflict and the like, "
                    + "have a @Catch method return one, or write the status first: @throws " + type.getSimpleName() + " 503 ...");
            return;
        }
        out.put("error:" + type.getQualifiedName(), new Failure(type, known != null ? known : written, when), source, at);
    }

    /** The status an exception ends up as, if it can be told from the types. */
    private Integer status(TypeElement thrown) {
        Set<String> asked = new LinkedHashSet<>();
        TypeElement error = thrown;
        for (String handler; (handler = handlerOf(error, asked)) != null; asked.add(handler)) {
            TypeMirror returns = routes.caught.get(handler);
            // a method for one of the framework's errors writes it in another shape and keeps its status; any other sets what it likes
            if (!isHttpError(returns)) return handler.startsWith(Routes.WEB) ? statusOfError(error.asType()) : null;
            error = (TypeElement) ((DeclaredType) returns).asElement();
        }
        return statusOfError(error.asType());
    }

    /**
     * The {@code @Catch} method that answers for an exception, looked for as the router does: the closest type, and not one
     * already asked. A method that returns a page is not among them, since an API client is passed on.
     */
    private String handlerOf(TypeElement thrown, Set<String> asked) {
        boolean http = isA(thrown.asType(), Routes.WEB + "HttpError");
        for (TypeElement c = thrown; c != null; c = c.getSuperclass() instanceof DeclaredType d ? (TypeElement) d.asElement() : null) {
            String name = c.getQualifiedName().toString();
            if (routes.caught.containsKey(name) && !asked.contains(name)) return name;
            // the router looks no further than HttpError for one
            if (http && name.equals(Routes.WEB + "HttpError")) break;
        }
        return null;
    }

    private boolean isHttpError(TypeMirror type) {
        return type.getKind() == TypeKind.DECLARED && isA(type, Routes.WEB + "HttpError");
    }

    /** Adds the body an answer to this exception has, by media type: problem details, unless a {@code @Catch} writes another. */
    private void errorBody(TypeElement thrown, Map<String, Set<Object>> content) {
        Set<String> asked = new LinkedHashSet<>();
        TypeElement error = thrown;
        for (String handler; (handler = handlerOf(error, asked)) != null; asked.add(handler)) {
            TypeMirror returns = routes.caught.get(handler);
            if (isHttpError(returns)) {
                error = (TypeElement) ((DeclaredType) returns).asElement();
                continue;
            }
            if (returns.getKind() == TypeKind.VOID) return;      // it writes the answer itself, and nobody knows what
            boolean text = graph.types.erasure(returns).toString().equals("java.lang.String");
            content.computeIfAbsent(text ? "text/plain" : "application/json", t -> new LinkedHashSet<>())
                    .add(text ? map("type", "string") : schemas.of(returns));
            return;
        }
        content.computeIfAbsent("application/problem+json", t -> new LinkedHashSet<>()).add(map("$ref", "#/components/schemas/Problem"));
    }

    private Integer statusOfError(TypeMirror type) {
        while (type instanceof DeclaredType d) {
            TypeElement e = (TypeElement) d.asElement();
            switch (e.getQualifiedName().toString()) {
                case Routes.WEB + "BadRequest" -> { return 400; }
                case Routes.WEB + "Unauthorized" -> { return 401; }
                case Routes.WEB + "Forbidden" -> { return 403; }
                case Routes.WEB + "NotFound" -> { return 404; }
                case Routes.WEB + "Conflict" -> { return 409; }
                default -> type = e.getSuperclass();
            }
        }
        return null;
    }

    private boolean isA(TypeMirror t, String name) {
        TypeElement wanted = graph.elements.getTypeElement(name);
        return wanted != null && graph.types.isSubtype(graph.types.erasure(t), graph.types.erasure(wanted.asType()));
    }

    /** The class a comment means by a name: comments are not compiled, so the imports have to be read. */
    private TypeElement resolve(String name, Element written, ExecutableElement route) {
        TypeElement found = null;
        Element holder = written instanceof TypeElement ? written : written.getEnclosingElement();
        List<ExecutableElement> signatures = new ArrayList<>();
        if (written instanceof ExecutableElement m) signatures.add(m);
        if (route != null && route != written) signatures.add(route);
        for (ExecutableElement signature : signatures) {
            for (TypeMirror thrown : signature.getThrownTypes()) {
                if (thrown instanceof DeclaredType d && d.asElement() instanceof TypeElement e
                        && (e.getSimpleName().contentEquals(name) || e.getQualifiedName().contentEquals(name))) found = e;
            }
        }
        List<String> candidates = new ArrayList<>();
        candidates.add(name);
        int dot = name.indexOf('.');
        String first = dot < 0 ? name : name.substring(0, dot);
        String rest = dot < 0 ? "" : name.substring(dot);
        for (String imported : imports(holder)) {
            if (imported.endsWith("." + first)) candidates.add(imported + rest);
            else if (imported.endsWith(".*")) candidates.add(imported.substring(0, imported.length() - 1) + name);
        }
        candidates.add(((TypeElement) holder).getQualifiedName() + "." + name);
        String pkg = env.getElementUtils().getPackageOf(holder).getQualifiedName().toString();
        candidates.add(pkg.isEmpty() ? name : pkg + "." + name);
        candidates.add("java.lang." + name);
        candidates.add(Routes.WEB + name);
        for (int i = 0; found == null && i < candidates.size(); i++) found = graph.elements.getTypeElement(candidates.get(i));
        if (found == null || !isA(found.asType(), "java.lang.Throwable")) {
            graph.error(written, "@throws " + name + ": no exception of that name is found; write its full name");
            return null;
        }
        return found;
    }

    private List<String> imports(Element type) {
        try {
            Trees trees = Trees.instance(env);
            TreePath path = trees.getPath(type);
            if (path == null) return List.of();
            List<String> out = new ArrayList<>();
            for (ImportTree tree : path.getCompilationUnit().getImports()) {
                if (!tree.isStatic()) out.add(tree.getQualifiedIdentifier().toString());
            }
            return out;
        } catch (IllegalArgumentException notJavac) {
            return List.of();   // another compiler, or a wrapped environment: full names still work
        }
    }

    private void companion(TypeElement type, List<Routes.Described> described) {
        if (!(Schemas.attribute(annotation(type, PACKAGE + "DocsFor"), "value", null) instanceof DeclaredType target)) return;
        TypeElement controller = (TypeElement) target.asElement();
        String where = type.getSimpleName().toString();
        Texts about = controllers.get(controller);
        if (about == null) {
            graph.error(type, "@DocsFor(" + controller.getSimpleName() + ".class): it has no route in the description");
            return;
        }
        typeText(about, type, where);
        for (ExecutableElement method : ElementFilter.methodsIn(type.getEnclosedElements())) {
            if (method.getModifiers().contains(Modifier.STATIC)) continue;
            List<Routes.Described> named = described.stream().filter(r -> r.controller().typeElement.equals(controller)
                    && r.method().getSimpleName().equals(method.getSimpleName())).toList();
            List<Routes.Described> same = named.stream().filter(r -> sameParameters(method, r.method())).toList();
            // without parameters, the name is enough when only one route has it
            if (same.isEmpty() && method.getParameters().isEmpty() && named.size() == 1) same = named;
            if (same.size() != 1) {
                graph.error(method, "no route of " + controller.getSimpleName() + " is " + method + ": use the name and parameters of one");
                continue;
            }
            ExecutableElement route = same.getFirst().method();
            methodText(texts.get(route), declared.get(route), method, route, "the Javadoc", "the annotations");
        }
    }

    private boolean sameParameters(ExecutableElement a, ExecutableElement b) {
        if (a.getParameters().size() != b.getParameters().size()) return false;
        for (int i = 0; i < a.getParameters().size(); i++) {
            if (!graph.types.isSameType(graph.types.erasure(a.getParameters().get(i).asType()),
                    graph.types.erasure(b.getParameters().get(i).asType()))) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ one operation

    private static final Pattern VARIABLE = Pattern.compile("\\{([^}]*)}");

    /**
     * OpenAPI allows one spelling of a path: {@code /x/{id}} and {@code /x/{name}} are the same one. The routes keep their
     * own names in the code; here the later one takes the names of the first.
     */
    private static void rename(Map<String, Object> operation, String from, String to) {
        List<String> old = VARIABLE.matcher(from).results().map(m -> m.group(1)).toList();
        List<String> names = VARIABLE.matcher(to).results().map(m -> m.group(1)).toList();
        if (!(operation.get("parameters") instanceof List<?> parameters)) return;
        for (Object each : parameters) {
            @SuppressWarnings("unchecked")
            Map<String, Object> parameter = (Map<String, Object>) each;
            int at = old.indexOf((String) parameter.get("name"));
            if (at >= 0 && "path".equals(parameter.get("in"))) parameter.put("name", names.get(at));
        }
    }

    private Map<String, Object> operation(Routes.Described route, Set<String> ids, Set<String> twice) {
        ExecutableElement method = route.method();
        TypeElement controller = route.controller().typeElement;
        Texts text = texts.get(method);
        String simple = method.getSimpleName().toString();
        String wanted = twice.contains(simple) ? tag(controller) + "_" + simple : simple;
        String id = wanted;
        for (int n = 2; !ids.add(id); n++) id = wanted + "_" + n;
        Map<String, Object> operation = map("tags", List.of(tag(controller)), "operationId", id);
        if (text.text("summary") != null) operation.put("summary", text.text("summary"));
        if (text.text("description") != null) operation.put("description", text.text("description"));

        List<Object> parameters = new ArrayList<>();
        Map<String, Object> fields = new LinkedHashMap<>();
        List<Object> requiredFields = new ArrayList<>();
        Map<String, Object> body = null;
        boolean upload = false;
        boolean form = false;
        boolean stream = false;
        String streamed = null;
        Map<String, Object> formSchema = null;
        for (Routes.Param p : route.params()) {
            String slot = p.element().getSimpleName().toString();
            String about = text.text("parameter:" + slot);
            String sample = text.text("sample:" + slot);
            switch (p.in()) {
                case "path", "query", "header", "cookie" -> {
                    Map<String, Object> schema = scalar(p.type());
                    Map<String, Object> parameter = map("name", p.name(), "in", p.in(), "required", p.required(), "schema", schema);
                    if (about != null) parameter.put("description", about);
                    if (sample != null) parameter.put("example", Schemas.typed(sample, schema));
                    parameters.add(parameter);
                }
                case "body" -> {
                    body = map("schema", schemas.of(p.type()));
                    if (about != null) body.put("description", about);
                    if (sample != null) body.put("sample", sample);
                }
                case "stream" -> {
                    stream = true;
                    streamed = about;
                }
                case "file", "files" -> {
                    upload = true;
                    Map<String, Object> file = map("type", "string", "contentMediaType", "application/octet-stream");
                    Map<String, Object> schema = p.in().equals("files") ? map("type", "array", "items", file) : file;
                    if (about != null) schema.put("description", about);
                    fields.put(p.name(), schema);
                    if (p.required()) requiredFields.add(p.name());
                }
                default -> {
                    form = true;
                    // Input<Record>: the form has the record's fields
                    if (p.type() instanceof DeclaredType d && d.getTypeArguments().size() == 1
                            && graph.types.erasure(d).toString().equals(Routes.WEB + "Input")) {
                        formSchema = schemas.of(d.getTypeArguments().getFirst());
                    }
                }
            }
        }
        if (!parameters.isEmpty()) operation.put("parameters", parameters);
        if (body != null) {
            Map<String, Object> content = map("schema", body.get("schema"));
            Map<String, Object> request = map("required", true, "content", map("application/json", content));
            if (body.containsKey("description")) request.put("description", body.get("description"));
            operation.put("requestBody", request);
        } else if (stream) {
            Map<String, Object> request = map("required", true, "content", map("application/octet-stream", map()));
            if (streamed != null) request.put("description", streamed);
            operation.put("requestBody", request);
        } else if (upload || form) {
            Map<String, Object> schema = map("type", "object");
            if (!fields.isEmpty()) schema.put("properties", fields);
            if (!requiredFields.isEmpty()) schema.put("required", requiredFields);
            if (formSchema != null && !upload) schema = formSchema;
            operation.put("requestBody", map("content",
                    map(upload ? "multipart/form-data" : "application/x-www-form-urlencoded", map("schema", schema))));
        }
        operation.put("responses", responses(route, text, body != null || upload || form || stream || !parameters.isEmpty()));
        String access = routes.accessKind(controller, method);
        if (graph.guarded && !access.equals("public")) {
            List<Object> any = new ArrayList<>();
            for (String scheme : securitySchemes().keySet()) any.add(map(scheme, List.of()));
            if (!any.isEmpty()) operation.put("security", any);
        }
        return operation;
    }

    /** A value taken from the path, the query, a header or a cookie: converted by us, not by json77. */
    private Map<String, Object> scalar(TypeMirror t) {
        if (t instanceof DeclaredType d && d.getTypeArguments().size() == 1) {
            String raw = graph.types.erasure(t).toString();
            if (raw.equals("java.util.Optional")) return scalar(d.getTypeArguments().getFirst());
            if (raw.equals("java.util.List")) return map("type", "array", "items", scalar(d.getTypeArguments().getFirst()));
        }
        if (t instanceof DeclaredType d && d.asElement().getKind() == ElementKind.ENUM) {
            List<Object> values = new ArrayList<>();
            for (Element constant : d.asElement().getEnclosedElements()) {
                if (constant.getKind() == ElementKind.ENUM_CONSTANT) values.add(constant.getSimpleName().toString());
            }
            return map("type", "string", "enum", values);
        }
        if (t.toString().endsWith("java.time.Duration")) return map("type", "string", "examples", List.of("30s"));
        return schemas.of(t);
    }

    private Map<String, Object> responses(Routes.Described route, Texts text, boolean takesInput) {
        ExecutableElement method = route.method();
        TypeElement controller = route.controller().typeElement;
        TypeMirror returns = method.getReturnType();
        Map<Integer, Map<String, Object>> responses = new TreeMap<>();
        String produces = text.text("produces");
        boolean optional = graph.types.erasure(returns).toString().equals("java.util.Optional");
        int success = 200;
        Map<String, Object> content = null;
        if (returns.getKind() == TypeKind.VOID) {
            if (!route.takesResponse()) success = 204;
            else if (produces != null) content = map(produces, map("schema", map("type", "string", "contentMediaType", produces)));
        } else if (graph.types.erasure(returns).toString().equals("java.lang.String")) {
            content = map(produces != null ? produces : "text/plain", map("schema", map("type", "string")));
        } else {
            content = map(produces != null ? produces : "application/json", map("schema", schemas.of(returns)));
        }
        Map<String, Object> ok = map("description", text.text("returns") != null ? text.text("returns") : REASONS.get(success));
        if (content != null) ok.put("content", content);
        responses.put(success, ok);

        Map<Integer, List<String>> errors = new TreeMap<>();
        // what may be thrown for each status, which says who writes its body
        Map<Integer, Set<TypeElement>> thrown = new TreeMap<>();
        if (takesInput) {
        if (takesInput) add(errors, 400, "A value is missing or invalid");
            thrown(thrown, 400, Routes.WEB + "BadRequest", Routes.WEB + "Invalid");
        }
        String access = routes.accessKind(controller, method);
        if (graph.guarded && !access.equals("public")) {
            add(errors, 401, "Not authenticated");
            thrown(thrown, 401, Routes.WEB + "Unauthorized");
        }
        if (graph.guarded && access.equals("restricted")) {
            add(errors, 403, "Not allowed");
            thrown(thrown, 403, Routes.WEB + "Forbidden");
        }
        if (optional) {
            add(errors, 404, "Not found");
            thrown(thrown, 404, Routes.WEB + "NotFound");
        }
        add(errors, 500, "Internal server error");
        thrown(thrown, 500, "java.lang.RuntimeException");

        Map<String, Failure> failures = new LinkedHashMap<>();
        // what is said for the whole controller, then what the route says in its place
        controllers.get(controller).values.values().forEach(v -> { if (v instanceof Failure f) failures.put(f.type().getQualifiedName().toString(), f); });
        for (TypeElement type : declared.get(method)) {
            if (failures.containsKey(type.getQualifiedName().toString())) continue;
            Integer known = status(type);
            if (known != null) failures.put(type.getQualifiedName().toString(), new Failure(type, known, ""));
        }
        text.values.values().forEach(v -> { if (v instanceof Failure f) failures.put(f.type().getQualifiedName().toString(), f); });
        Map<Integer, List<String>> own = new TreeMap<>();
        for (Failure f : failures.values()) {
            add(own, f.status(), "`" + f.type().getSimpleName() + "`" + (f.when().isEmpty() ? "" : ": " + f.when()));
            thrown.computeIfAbsent(f.status(), s -> new LinkedHashSet<>()).add(f.type());
        }
        own.forEach((status, lines) -> {
            List<String> all = errors.computeIfAbsent(status, s -> new ArrayList<>());
            all.addAll(lines);
        });
        errors.forEach((status, lines) -> {
            if (responses.containsKey(status)) return;
            String description = lines.size() == 1 ? lines.getFirst() : "- " + String.join("\n- ", lines);
            Map<String, Set<Object>> bodies = new LinkedHashMap<>();
            thrown.get(status).forEach(type -> errorBody(type, bodies));
            Map<String, Object> media = map();
            bodies.forEach((type, shapes) -> media.put(type,
                    map("schema", shapes.size() == 1 ? shapes.iterator().next() : map("oneOf", List.copyOf(shapes)))));
            Map<String, Object> response = map("description", description);
            if (!media.isEmpty()) response.put("content", media);
            responses.put(status, response);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        responses.forEach((status, response) -> out.put(String.valueOf(status), response));
        return out;
    }

    private void thrown(Map<Integer, Set<TypeElement>> thrown, int status, String... types) {
        for (String type : types) thrown.computeIfAbsent(status, s -> new LinkedHashSet<>()).add(graph.elements.getTypeElement(type));
    }

    private static void add(Map<Integer, List<String>> errors, int status, String line) {
        errors.computeIfAbsent(status, s -> new ArrayList<>()).add(line);
    }

    private static Map<String, Object> problem() {
        return map("type", "object", "description", "RFC 9457 problem details", "properties", map(
                "status", map("type", "integer"),
                "detail", map("type", "string"),
                "errors", map("type", "array", "description", "The fields that broke a constraint", "items",
                        map("type", "object", "properties", map("field", map("type", "string"), "message", map("type", "string"))))),
                "required", List.of("status"));
    }

    private Map<String, Object> securitySchemes() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!graph.guarded) return out;
        if (uses("TokenLogin") || uses("Jwt")) out.put("bearer", map("type", "http", "scheme", "bearer"));
        if (uses("ApiKeys")) out.put("apiKey", map("type", "apiKey", "in", "header", "name", "X-API-Key"));
        if (uses("BasicAuth")) out.put("basic", map("type", "http", "scheme", "basic"));
        return out;
    }

    private boolean uses(String component) {
        TypeElement type = graph.elements.getTypeElement(Routes.SECURITY + component);
        return type != null && !graph.candidates(type.asType()).isEmpty();
    }

    private Map<String, Object> info() {
        Javadoc javadoc = Javadoc.parse(docs.doc(graph.app));
        AnnotationMirror doc = annotation(graph.app, PACKAGE + "Doc");
        // a class comment is a sentence, not a title: the title is @Doc or the name, the comment describes
        String title = doc == null ? "" : string(doc, "value");
        if (title.isEmpty()) {
            title = graph.app.getSimpleName().toString();
            if (title.length() > 3 && title.endsWith("App")) title = title.substring(0, title.length() - 3);
        }
        Map<String, Object> info = map("title", title, "version", "1.0.0");
        String description = doc == null ? "" : string(doc, "description");
        if (!description.isEmpty() && javadoc.text() != null) {
            graph.error(graph.app, "the description of the API is written twice: in Javadoc and in @Doc");
        }
        if (description.isEmpty()) description = javadoc.text();
        if (description != null && !description.isEmpty()) info.put("description", description);
        return info;
    }

    // ------------------------------------------------------------------ files

    @SuppressWarnings("unchecked")
    private void files(List<Routes.Described> described, Map<ExecutableElement, Map<String, Object>> operations) throws IOException {
        Path folder = output.resolve("api-docs");
        if (!Files.isDirectory(folder)) return;
        List<Path> files;
        try (Stream<Path> list = Files.list(folder)) {
            files = list.sorted().toList();
        }
        for (Path file : files) {
            String name = file.getFileName().toString();
            Matcher example = EXAMPLE_FILE.matcher(name);
            Matcher prose = TEXT_FILE.matcher(name);
            if (!example.matches() && !prose.matches()) {
                fileError(name, "the name is not <Controller>.md, <Controller>.<method>.md, or <Controller>.<method>.<status or request>.json");
                continue;
            }
            Matcher m = example.matches() ? example : prose;
            String content = Files.readString(file, StandardCharsets.UTF_8).strip();
            String method = m.group(2);
            if (method == null) {
                List<TypeElement> named = controllers.keySet().stream().filter(c -> c.getSimpleName().contentEquals(m.group(1))).toList();
                if (named.size() != 1) fileError(name, "there is no one controller named " + m.group(1) + " in the description");
                else controllers.get(named.getFirst()).put("description", content, "api-docs/" + name, graph.app);
                continue;
            }
            List<Routes.Described> routesNamed = described.stream().filter(r -> name(r).equals(m.group(1) + "." + method)).toList();
            if (routesNamed.size() != 1) {
                fileError(name, routesNamed.isEmpty() ? "there is no route " + m.group(1) + "." + method
                        : "several routes are named " + m.group(1) + "." + method);
                continue;
            }
            ExecutableElement route = routesNamed.getFirst().method();
            Map<String, Object> operation = operations.get(route);
            if (m == prose) {
                texts.get(route).put("description", content, "api-docs/" + name, graph.app);
                if (texts.get(route).text("description") != null) operation.put("description", texts.get(route).text("description"));
                continue;
            }
            String which = m.group(3);
            Map<String, Object> holder = which.equals("request") ? (Map<String, Object>) operation.get("requestBody")
                    : (Map<String, Object>) ((Map<String, Object>) operation.get("responses")).get(which);
            if (holder == null || !(holder.get("content") instanceof Map<?, ?> types) || types.size() != 1) {
                fileError(name, which.equals("request") ? "the route takes no body" : "the route has no answer " + which + " with a body");
                continue;
            }
            Map<String, Object> media = (Map<String, Object>) types.values().iterator().next();
            Object value;
            try {
                value = Json77.builder().build().read(content, Object.class);
            } catch (RuntimeException e) {
                fileError(name, "not JSON: " + e.getMessage());
                continue;
            }
            String wrong = check((Map<String, Object>) media.get("schema"), value, "$", which.equals("request"));
            if (wrong != null) {
                fileError(name, wrong);
                continue;
            }
            texts.get(route).put("example:" + which, content, "api-docs/" + name, graph.app);
            media.put("example", value);
        }
    }

    private void fileError(String file, String message) { graph.error(graph.app, "api-docs/" + file + ": " + message); }

    /** What is wrong with an example, or null. */
    @SuppressWarnings("unchecked")
    private String check(Map<String, Object> schema, Object value, String at, boolean request) {
        if (schema.get("$ref") instanceof String ref) {
            String name = ref.substring(ref.lastIndexOf('/') + 1);
            Map<String, Object> named = name.equals("Problem") ? problem() : (Map<String, Object>) schemas.components().get(name);
            return check(named, value, at, request);
        }
        if (schema.get("anyOf") instanceof List<?> options) {
            return value == null ? null : check((Map<String, Object>) options.getFirst(), value, at, request);
        }
        if (schema.get("oneOf") instanceof List<?> options) {
            for (Object option : options) if (check((Map<String, Object>) option, value, at, request) == null) return null;
            return at + " fits none of the possible shapes";
        }
        if (schema.get("allOf") instanceof List<?> parts) {
            if (parts.size() == 1) return check((Map<String, Object>) parts.getFirst(), value, at, request);
            // a subtype: its tag, and the members of the type itself
            Map<String, Object> properties = new LinkedHashMap<>();
            List<Object> required = new ArrayList<>();
            for (Object part : parts) {
                Map<String, Object> resolved = (Map<String, Object>) part;
                if (resolved.get("$ref") instanceof String ref) {
                    resolved = (Map<String, Object>) schemas.components().get(ref.substring(ref.lastIndexOf('/') + 1));
                }
                if (resolved.get("properties") instanceof Map<?, ?> p) properties.putAll((Map<String, Object>) p);
                if (resolved.get("required") instanceof List<?> r) required.addAll(r);
            }
            return check(map("type", "object", "properties", properties, "required", required), value, at, request);
        }
        Object declared = schema.get("type") instanceof List<?> either ? either.getFirst() : schema.get("type");
        if (value == null && schema.get("type") instanceof List<?>) return null;
        if (!(declared instanceof String type)) return null;
        if (schema.get("enum") instanceof List<?> allowed && !allowed.contains(value)) return at + " is not one of " + allowed;
        switch (type) {
            case "object" -> {
                if (!(value instanceof Map<?, ?> object)) return at + " should be an object";
                Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
                if (schema.get("required") instanceof List<?> required) {
                    for (Object name : required) {
                        Map<String, Object> property = (Map<String, Object>) properties.get(name);
                        boolean absent = property.containsKey(request ? "readOnly" : "writeOnly");
                        if (!absent && object.get(name) == null) return at + "." + name + " is missing";
                    }
                }
                for (var entry : object.entrySet()) {
                    Object expected = properties == null ? null : properties.get(entry.getKey());
                    if (expected == null) expected = schema.get("additionalProperties");
                    if (expected == null) {
                        if (properties != null) return at + "." + entry.getKey() + " is not a property";
                        continue;
                    }
                    if (entry.getValue() == null) continue;
                    String wrong = check((Map<String, Object>) expected, entry.getValue(), at + "." + entry.getKey(), request);
                    if (wrong != null) return wrong;
                }
            }
            case "array" -> {
                if (!(value instanceof List<?> list)) return at + " should be an array";
                for (int i = 0; i < list.size(); i++) {
                    String wrong = check((Map<String, Object>) schema.get("items"), list.get(i), at + "[" + i + "]", request);
                    if (wrong != null) return wrong;
                }
            }
            case "string" -> {
                if (!(value instanceof String)) return at + " should be a string";
            }
            case "integer" -> {
                if (!(value instanceof Integer || value instanceof Long || value instanceof java.math.BigInteger)) return at + " should be a whole number";
            }
            case "number" -> {
                if (!(value instanceof Number)) return at + " should be a number";
            }
            case "boolean" -> {
                if (!(value instanceof Boolean)) return at + " should be true or false";
            }
            default -> { }
        }
        return null;
    }
}
