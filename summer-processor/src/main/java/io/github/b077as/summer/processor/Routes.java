package io.github.b077as.summer.processor;

import io.github.b077as.json.processor.NativeHints;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Converters;
import io.github.b077as.summer.core.Default;

import javax.lang.model.element.AnnotationMirror;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** Turns the methods of {@code @Controller} classes into route registrations: how each parameter is bound, checked at build time. */
final class Routes {
    static final String WEB = "io.github.b077as.summer.web.";
    static final String CONTROLLER = WEB + "Controller";
    static final String ROUTER = WEB + "Router";
    static final String SOCKET = WEB + "Socket";
    static final String STOMP = "io.github.b077as.summer.stomp.Stomp";
    static final String SECURITY = "io.github.b077as.summer.security.";
    static final String TOPIC = "io.github.b077as.summer.stomp.Topic";

    static boolean isTopic(ExecutableElement method) { return annotation(method, TOPIC) != null; }

    static boolean hasTopic(TypeElement type) {
        return ElementFilter.methodsIn(type.getEnclosedElements()).stream().anyMatch(Routes::isTopic);
    }
    static final String JSON_SOCKET = WEB + "JsonSocket";
    static final String RECEIVE = WEB + "Receive";

    static boolean isReceive(ExecutableElement method) { return annotation(method, RECEIVE) != null; }

    static List<ExecutableElement> receiving(TypeElement type) {
        return ElementFilter.methodsIn(type.getEnclosedElements()).stream().filter(Routes::isReceive).toList();
    }

    /** The class a {@code @Receive} names as its socket, or null. */
    static TypeMirror receiveOn(ExecutableElement method) {
        for (var entry : annotation(method, RECEIVE).getElementValues().entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals("on") && entry.getValue().getValue() instanceof TypeMirror t) return t;
        }
        return null;
    }

    static final String SOCKET_HANDLER = "io.github.b077as.summer.http.SocketHandler";
    static final String HTTP = "io.github.b077as.summer.http.";
    private static final List<String> VERBS = List.of("Get", "Post", "Put", "Patch", "Delete");
    private static final Pattern VARIABLE = Pattern.compile("\\{([A-Za-z_$][A-Za-z0-9_$]*)}");

    private final Graph graph;
    private final WiringWriter writer;
    private final NativeHints hints;
    private final Map<String, String> taken = new HashMap<>();
    /** Parameter types a {@code Resolver} component supplies, by erased name, and that component. */
    final Map<String, Node> resolvers = new HashMap<>();
    final Validators validators;

    Routes(Graph graph, WiringWriter writer, NativeHints hints) {
        this.graph = graph;
        this.writer = writer;
        this.hints = hints;
        this.validators = new Validators(graph, writer);
    }

    private static AnnotationMirror annotation(Element e, String qualifiedName) {
        for (AnnotationMirror m : e.getAnnotationMirrors()) {
            if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(qualifiedName)) return m;
        }
        return null;
    }

    static boolean isController(Element e) { return annotation(e, CONTROLLER) != null; }

    static boolean isSocket(Element e) { return annotation(e, SOCKET) != null; }

    /** A component that the router serves. */
    static boolean isEndpoint(Element e) { return isController(e) || isSocket(e); }

    private static String value(AnnotationMirror m) {
        return m.getElementValues().entrySet().stream().filter(e -> e.getKey().getSimpleName().contentEquals("value")).findFirst()
                .map(e -> String.valueOf(e.getValue().getValue())).orElse("");
    }

    static boolean isCatch(ExecutableElement method) { return annotation(method, WEB + "Catch") != null; }

    static boolean hasCatch(TypeElement type) {
        return ElementFilter.methodsIn(type.getEnclosedElements()).stream().anyMatch(Routes::isCatch);
    }

    static boolean isRoute(ExecutableElement method) {
        return VERBS.stream().anyMatch(v -> annotation(method, WEB + v) != null);
    }

    /** One value a route takes: where from, under which name, and whether it must be there. */
    record Param(String name, String in, TypeMirror type, boolean required, VariableElement element) { }

    /** A route as registered: what the API description is made of. */
    record Described(Node controller, ExecutableElement method, String verb, String path, List<Param> params, boolean takesResponse) { }

    final List<Described> described = new ArrayList<>();
    /** The site whose router is being filled; two sites may have the same path. */
    private String site = "";
    /** By the name of each exception a {@code @Catch} takes: what its method returns. */
    final Map<String, TypeMirror> caught = new HashMap<>();
    private List<Param> params;

    private void param(VariableElement p, String name, String in, boolean required) {
        params.add(new Param(name, in, p.asType(), required, p));
    }

    /** {@code public}, {@code restricted} to roles or a permission, or {@code unsaid}: anyone logged in, or the path rules. */
    String accessKind(TypeElement type, ExecutableElement method) {
        Element at = restricts(method) ? method : type;
        if (!restricts(at)) return "unsaid";
        if (annotation(at, SECURITY + "Public") != null) return "public";
        AnnotationMirror allow = annotation(at, SECURITY + "Allow");
        boolean roles = allow != null && !allow.getElementValues().isEmpty();
        return roles || annotation(at, SECURITY + "Can") != null ? "restricted" : "unsaid";
    }

    /** The registrations for one controller, as statements on {@code router}. */
    String register(Node controller, String site) {
        this.site = site;
        TypeElement type = controller.typeElement;
        String prefix = isController(type) ? value(annotation(type, CONTROLLER)) : "";   // a component with only @Catch methods
        StringBuilder out = new StringBuilder();
        int found = 0;
        int before = described.size();
        if (isSocket(type)) socket(controller, out);
        for (ExecutableElement method : ElementFilter.methodsIn(type.getEnclosedElements())) {
            if (isTopic(method)) {
                topic(controller, method, out);
                continue;
            }
            if (isCatch(method)) {
                found++;
                if (isRoute(method)) graph.error(method, "a method is either a route or a @Catch, not both");
                else catches(controller, method, out);
                continue;
            }
            for (String verb : VERBS) {
                AnnotationMirror mapping = annotation(method, WEB + verb);
                if (mapping == null) continue;
                found++;
                route(controller, method, verb.toUpperCase(java.util.Locale.ROOT), join(prefix, value(mapping)), out);
            }
        }
        if (found == 0 && isController(type)) graph.error(type, "@Controller " + type.getSimpleName() + " has no @Get, @Post, @Put, @Patch or @Delete method");
        if (!site.isEmpty()) while (described.size() > before) described.removeLast();   // the API description is of the main site
        return out.toString();
    }

    /**
     * The access argument of a registration, with its comma, or nothing if no annotation speaks. A method's annotations
     * replace those of its class; {@code @Limit} does so on its own, and is counted under {@code route}.
     */
    private String access(TypeElement type, ExecutableElement method, String route) {
        return access(method != null && restricts(method) ? method : type,
                method != null && annotation(method, SECURITY + "Limit") != null ? method : type, route);
    }

    /** As above, with who may call read from {@code from} and the limit from {@code at}. */
    private String access(Element from, Element at, String route) {
        String who = who(from);
        AnnotationMirror limit = annotation(at, SECURITY + "Limit");
        if (limit == null) return who;
        if (!graph.guarded) graph.error(at, "nothing enforces this annotation: add @Use(Security.class) to the application");
        int max = 0;
        String per = "";
        for (var entry : limit.getElementValues().entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals("value")) max = (Integer) entry.getValue().getValue();
            else per = (String) entry.getValue().getValue();
        }
        long millis = 0;
        try {
            Duration time = Converters.DURATION.parse().apply(per);
            // within what RateLimiter takes, and whole milliseconds because that is what is written
            if (time.compareTo(Duration.ofDays(3650)) <= 0 && time.equals(Duration.ofMillis(time.toMillis()))) millis = time.toMillis();
        } catch (RuntimeException unreadable) {
            millis = 0;
        }
        if (max < 1 || millis < 1 || max > millis * 1000) {
            graph.error(at, "@Limit is at least 1 call in a positive time such as 10s or 1h, and at most one a microsecond");
            return who;
        }
        String base = who.isEmpty() ? WEB + "Access.UNSAID" : who.substring(0, who.length() - 2);
        return base + ".limited(" + WiringWriter.quote(route.strip()) + ", " + max + ", " + millis + "L), ";
    }

    /** The routes of {@code summer-monitor}: open, as they say nothing, or ask for a token themselves. */
    static boolean isMonitor(Element type) {
        return type instanceof TypeElement t && t.getQualifiedName().contentEquals("io.github.b077as.summer.monitor.MonitorRoutes");
    }

    private String who(Element at) {
        if (isMonitor(at)) return WEB + "Access.PUBLIC, ";
        if (!restricts(at)) return "";
        AnnotationMirror open = annotation(at, SECURITY + "Public");
        AnnotationMirror allow = annotation(at, SECURITY + "Allow");
        AnnotationMirror can = annotation(at, SECURITY + "Can");
        if (open != null && (allow != null || can != null)) {
            graph.error(at, "@Public opens to anyone: it cannot be combined with @Allow or @Can");
            return "";
        }
        if (!graph.guarded) graph.error(at, "nothing enforces this annotation: add @Use(Security.class) to the application");
        if (open != null) return WEB + "Access.PUBLIC, ";
        String permission = can == null ? "" : value(can);
        if (can != null && permission.isBlank()) graph.error(at, "@Can names a permission");
        StringBuilder out = new StringBuilder(WEB + "Access.allow(").append(WiringWriter.quote(permission));
        if (allow != null) {
            for (var entry : allow.getElementValues().values()) {
                for (Object role : (List<?>) entry.getValue()) {
                    String name = String.valueOf(((javax.lang.model.element.AnnotationValue) role).getValue());
                    if (name.isBlank()) graph.error(at, "@Allow names roles: a blank one is a mistake");
                    out.append(", ").append(WiringWriter.quote(name));
                }
            }
        }
        return out.append("), ").toString();
    }

    private static boolean restricts(Element e) {
        return annotation(e, SECURITY + "Public") != null || annotation(e, SECURITY + "Allow") != null
                || annotation(e, SECURITY + "Can") != null;
    }

    /** A {@code @Topic} method as a registration on the application's STOMP endpoint. */
    private void topic(Node holder, ExecutableElement method, StringBuilder out) {
        if (!callable(method, "a @Topic")) return;
        String destination = value(annotation(method, TOPIC));
        if (!destination.startsWith("/") || destination.startsWith("/topic/")) {
            graph.error(method, "a @Topic destination starts with / and is not under /topic/, which only the server publishes to");
            return;
        }
        StringJoiner arguments = new StringJoiner(", ", "(", ")");
        TypeMirror message = null;
        for (VariableElement p : method.getParameters()) {
            String raw = graph.types.erasure(p.asType()).toString();
            if (raw.equals(HTTP + "Request")) {
                arguments.add("request");
            } else if (message == null && p.asType() instanceof DeclaredType d && d.getTypeArguments().isEmpty()) {
                message = p.asType();
                arguments.add("message");
            } else {
                graph.error(p, "a @Topic method takes the message (a String, or a class or record that is not generic) and optionally Request");
                return;
            }
        }
        if (message == null) {
            graph.error(method, "a @Topic method needs a parameter for the message");
            return;
        }
        String previous = taken.putIfAbsent(site + " SEND " + destination, holder.typeElement.getSimpleName().toString());
        if (previous != null) graph.error(method, "two @Topic methods for " + destination + ": " + previous + " and " + holder.typeElement.getSimpleName());
        if (graph.stomp == null) return;            // reported once, for the application
        hints.add(message);
        String access = access(holder.typeElement, method, site + " SEND " + destination);
        if (access.isEmpty()) access = WEB + "Access.UNSAID, ";
        String constraints = validators.lambda(message, method, "");
        String call = holder.field + "." + method.getSimpleName() + (constraints == null ? arguments.toString() : arguments.toString()
                .replace("message", WEB + "Check.<" + writer.type(message) + ">valid(message, " + constraints + ")"));
        out.append("        ").append(graph.stomp.field).append(".on(").append(WiringWriter.quote(destination)).append(", ")
                .append(graph.types.erasure(message)).append(".class, (message, request) -> router.message(").append(access)
                .append(WiringWriter.quote(destination)).append(", ").append(WiringWriter.quote(destination)).append(", () -> ")
                .append(call).append("));\n");
    }

    /** A {@code @Receive} method as a registration on its {@code JsonSocket}, in the router that serves the socket. */
    private void receive(Node endpoint, String path, Node holder, ExecutableElement method, StringBuilder out) {
        if (!callable(method, "a @Receive")) return;
        String type = value(annotation(method, RECEIVE));
        String owner = holder.typeElement.getSimpleName().toString();
        if (type.isBlank() || type.equals("ERROR")) {
            graph.error(method, type.isBlank() ? "@Receive names the type of the message" : "the message type ERROR is what refusals are sent as");
            return;
        }
        if (method.getReturnType().getKind() != TypeKind.VOID) {
            graph.error(method, "a @Receive method returns void: answer with " + endpoint.typeElement.getSimpleName() + ".send");
            return;
        }
        TypeMirror kept = graph.supplied(endpoint.type, graph.elements.getTypeElement(JSON_SOCKET));
        StringJoiner arguments = new StringJoiner(", ", "(", ")");
        String payload = null;
        for (VariableElement p : method.getParameters()) {
            TypeMirror t = p.asType();
            String raw = graph.types.erasure(t).toString();
            if (raw.equals(HTTP + "WebSocket")) {
                arguments.add("socket");
            } else if (kept != null && graph.types.isSameType(graph.types.erasure(t), graph.types.erasure(kept))) {
                arguments.add("from");
            } else if (payload == null && t instanceof DeclaredType d && d.getTypeArguments().isEmpty() && !raw.startsWith(HTTP)
                    && ((TypeElement) d.asElement()).getTypeParameters().isEmpty()) {
                hints.add(t);
                payload = "payload.as(" + typeExpression(t, p) + ")";
                String constraints = validators.lambda(t, p, "");
                if (constraints != null) payload = WEB + "Check.<" + writer.type(t) + ">valid(" + payload + ", " + constraints + ")";
                arguments.add(payload);
            } else {
                graph.error(p, "a @Receive method takes the payload (one class or record that is not generic), "
                        + (kept == null ? "what connected() returns" : graph.simple(kept)) + " for the sender, and WebSocket");
                return;
            }
        }
        String previous = taken.putIfAbsent("RECEIVE " + endpoint.typeElement.getQualifiedName() + " " + type, owner);
        if (previous != null) {
            graph.error(method, "two @Receive methods for " + type + " on " + endpoint.typeElement.getSimpleName() + ": " + previous + " and " + owner);
            return;
        }
        String access = access(endpoint, path, holder, method, type);
        String what = WiringWriter.quote(path + " " + type);
        out.append("        ").append(holder.conditions.isEmpty() ? "" : "if (" + holder.field + " != null) ")
                .append(endpoint.field).append(".on(").append(WiringWriter.quote(type)).append(", (payload, from, socket) -> router.message(")
                .append(access).append(WiringWriter.quote(path)).append(", ").append(what).append(", () -> ")
                .append(holder.field).append('.').append(method.getSimpleName()).append(arguments).append("));\n");
    }

    /**
     * The access argument of a message, with its comma: {@code null} when the check of the opening request says it all. The
     * socket's own {@code @Limit} is about opening it.
     */
    private String access(Node endpoint, String path, Node holder, ExecutableElement method, String type) {
        boolean own = holder == endpoint;
        Element who = restricts(method) ? method : !own && restricts(holder.typeElement) ? holder.typeElement : null;
        Element limit = annotation(method, SECURITY + "Limit") != null ? method
                : !own && annotation(holder.typeElement, SECURITY + "Limit") != null ? holder.typeElement : null;
        if (who != null && annotation(who, SECURITY + "Public") != null && annotation(endpoint.typeElement, SECURITY + "Public") == null) {
            graph.error(who, "@Public opens nothing here: whoever sends a message has opened the socket, so it goes on "
                    + endpoint.typeElement.getSimpleName());
        }
        if (who == null && limit == null) return "null, ";
        String access = access(who == null ? endpoint.typeElement : who, limit == null ? method : limit, site + " RECEIVE " + path + " " + type);
        return access.isEmpty() ? "null, " : access;
    }

    /** A {@code @Socket} component as a registration on {@code router}. */
    private void socket(Node holder, StringBuilder out) {
        TypeElement type = holder.typeElement;
        String path = join("", value(annotation(type, SOCKET)));
        if (isController(type)) graph.error(type, "a class is either a @Controller or a @Socket");
        else if (!isA(type.asType(), SOCKET_HANDLER)) graph.error(type, "@Socket " + type.getSimpleName() + " must implement SocketHandler");
        else if (path.indexOf('{') >= 0) graph.error(type, "a @Socket path has no variables");
        else {
            String previous = taken.putIfAbsent(site + " GET" + (path.equals("/") ? "/" : path), type.getSimpleName().toString());
            if (previous != null) graph.error(type, "two routes for GET " + path + ": " + previous + " and " + type.getSimpleName());
            out.append("        router.socket(").append(WiringWriter.quote(path)).append(", ").append(access(type, null, site + " GET " + path))
                    .append(holder.field).append(");\n");
            if (graph.guarded && isA(type.asType(), STOMP)) {
                out.append("        ").append(holder.field).append(".authorize(destination -> router.message(")
                        .append(WEB + "Access.UNSAID, destination, destination, () -> { }));\n");
            }
            for (Graph.Received r : graph.received.getOrDefault(holder, List.of())) receive(holder, path, r.holder(), r.method(), out);
        }
    }

    private static String join(String prefix, String path) {
        StringBuilder out = new StringBuilder();
        for (String part : new String[]{prefix, path}) {
            if (part.isEmpty() || part.equals("/")) continue;
            boolean slash = part.startsWith("/");
            if (!out.isEmpty() && out.charAt(out.length() - 1) == '/') out.append(slash ? part.substring(1) : part);   // "/api/" and "/x"
            else out.append(slash ? "" : "/").append(part);
        }
        return out.isEmpty() ? "/" : out.toString();
    }

    private boolean callable(ExecutableElement method, String what) {
        if (method.getModifiers().contains(Modifier.PRIVATE) || method.getModifiers().contains(Modifier.STATIC)
                || (!method.getModifiers().contains(Modifier.PUBLIC) && !graph.samePackage(method))) {
            graph.error(method, what + " method must be a visible instance method: not private or static, and public outside the application's package");
            return false;
        }
        if (graph.throwsMore(method)) {
            graph.error(method, what + " method cannot throw Throwable: say Exception");
            return false;
        }
        return true;
    }

    /** A {@code @Catch} method as a registration on {@code router}. */
    private void catches(Node holder, ExecutableElement method, StringBuilder out) {
        if (!callable(method, "a @Catch")) return;
        StringJoiner arguments = new StringJoiner(", ", "(", ")");
        TypeElement thrown = null;
        boolean takesResponse = false;
        for (VariableElement p : method.getParameters()) {
            TypeMirror t = p.asType();
            String raw = graph.types.erasure(t).toString();
            if (raw.equals(HTTP + "Request")) {
                arguments.add("call.request()");
            } else if (raw.equals(HTTP + "Response")) {
                takesResponse = true;
                arguments.add("call.response()");
            } else if (thrown == null && isA(t, "java.lang.Exception")) {
                thrown = (TypeElement) ((DeclaredType) t).asElement();
                arguments.add("thrown");
            } else {
                graph.error(p, "a @Catch method takes one exception, and optionally Request and Response");
                return;
            }
        }
        if (thrown == null) {
            graph.error(method, "a @Catch method needs a parameter for the exception it handles");
            return;
        }
        if (!graph.canSee(thrown)) {
            graph.error(method, thrown.getQualifiedName() + " is not visible to the generated wiring: make it public");
            return;
        }
        String where = holder.typeElement.getSimpleName() + "." + method.getSimpleName() + "()";
        String previous = taken.putIfAbsent(site + " @Catch " + thrown.getQualifiedName(), where);
        if (previous != null) graph.error(method, "two @Catch methods for " + thrown.getSimpleName() + ": " + previous + " and " + where);

        String invocation = holder.field + "." + method.getSimpleName() + arguments;
        TypeMirror returns = method.getReturnType();
        boolean page = returns instanceof DeclaredType d && PageCompiler.viewAnnotation(d.asElement()) != null;
        // for the API description, which is of the main site; API clients do not get the page
        if (!page && site.isEmpty()) caught.put(thrown.getQualifiedName().toString(), returns);
        String statement;
        if (isA(returns, WEB + "HttpError")) {
            statement = "throw " + invocation + ";";
        } else if (page) {
            statement = "call.errorPage(thrown);\n            " + PageCompiler.generatedName(graph.env, (TypeElement) ((DeclaredType) returns).asElement())
                    + ".render(call, " + invocation + ", " + pages() + ");";
            addressed(returns, out);
        } else if (!takesResponse) {
            graph.error(method, "say which status to answer with: return an HttpError such as NotFound or a @View, or take Response and set it");
            return;
        } else if (returns.getKind() == TypeKind.VOID) {
            statement = invocation + ";";
        } else if (is(returns, "java.lang.String")) {
            statement = "call.text(" + invocation + ");";
        } else {
            hints.add(returns);
            statement = "call.json(" + invocation + ");";
        }
        out.append("        router.onError(").append(thrown.getQualifiedName()).append(".class, (thrown, call) -> {\n            ")
                .append(statement).append("\n        });\n");
    }

    private String pages() {
        Node pages = graph.pages();
        return pages == null ? "null" : pages.field;
    }

    /** A page with full addresses needs the one of this site, and it is the start that should say so. */
    private void addressed(TypeMirror view, StringBuilder out) {
        out.append("        if (").append(PageCompiler.generatedName(graph.env, (TypeElement) ((DeclaredType) view).asElement())).append(".ADDRESSED) router.url();\n");
    }

    private boolean isA(TypeMirror t, String name) {
        TypeElement wanted = graph.elements.getTypeElement(name);
        return t.getKind() == TypeKind.DECLARED && wanted != null && graph.types.isSubtype(t, wanted.asType());
    }

    private void route(Node controller, ExecutableElement method, String verb, String path, StringBuilder out) {
        if (!callable(method, "a route")) return;
        Set<String> variables = new LinkedHashSet<>();
        StringBuilder shape = new StringBuilder(verb);
        for (String segment : path.substring(1).split("/", -1)) {
            var m = VARIABLE.matcher(segment);
            if (m.matches()) {
                if (!variables.add(m.group(1))) graph.error(method, "{" + m.group(1) + "} appears twice in " + path);
                shape.append("/{}");
            } else {
                if (segment.indexOf('{') >= 0 || segment.indexOf('}') >= 0 || segment.indexOf('?') >= 0) {
                    graph.error(method, path + ": a segment is either plain text or exactly {name}");
                }
                shape.append('/').append(segment);
            }
        }
        String where = controller.typeElement.getSimpleName() + "." + method.getSimpleName() + "()";
        String previous = taken.putIfAbsent(site + " " + shape, where);
        if (previous != null) graph.error(method, "two routes for " + verb + " " + path + ": " + previous + " and " + where);

        StringJoiner arguments = new StringJoiner(", ", "(", ")");
        Set<String> unused = new LinkedHashSet<>(variables);
        boolean[] body = {false};
        boolean takesResponse = false;
        params = new ArrayList<>();
        described.add(new Described(controller, method, verb, path, params, method.getParameters().stream()
                .anyMatch(p -> graph.types.erasure(p.asType()).toString().equals(HTTP + "Response"))));
        for (VariableElement p : method.getParameters()) {
            takesResponse |= graph.types.erasure(p.asType()).toString().equals(HTTP + "Response");
            String argument = bind(p, verb, variables, unused, body);
            if (argument != null) arguments.add(argument);
        }
        boolean raw = params.stream().anyMatch(p -> p.in().equals("stream"));
        boolean form = params.stream().anyMatch(p -> p.in().startsWith("f"));        // file, files, form
        if (raw && form) graph.error(method, "an InputStream is the whole body: a form cannot be read beside it");
        long maxBody = maxBody(method, verb, raw || form || body[0] || method.getParameters().stream()
                .anyMatch(p -> graph.types.erasure(p.asType()).toString().equals(HTTP + "Request") || resolvers.containsKey(graph.types.erasure(p.asType()).toString())));
        for (String variable : unused) graph.error(method, "path variable {" + variable + "} has no parameter named " + variable);

        String invocation = controller.field + "." + method.getSimpleName() + arguments;
        TypeMirror returns = method.getReturnType();
        String statement;
        Element returned = returns instanceof DeclaredType d ? d.asElement() : null;
        boolean optional = is(returns, "java.util.Optional") && argument(returns) instanceof DeclaredType;
        if (optional) returned = ((DeclaredType) argument(returns)).asElement();
        if (returned != null && PageCompiler.viewAnnotation(returned) != null) {
            described.removeLast();   // a page is not part of the API
            String model = optional ? invocation + ".orElseThrow(() -> new " + WEB + "NotFound(\"not found\"))" : invocation;
            statement = PageCompiler.generatedName(graph.env, (TypeElement) returned) + ".render(call, " + model + ", " + pages() + ");";
            addressed(returned.asType(), out);
        } else if (isA(returns, WEB + "HttpError")) {
            described.removeLast();   // it only leads elsewhere, or refuses
            statement = "throw " + invocation + ";";
        } else if (is(returns, WEB + "Sitemap")) {
            described.removeLast();
            out.append("        router.url();\n");
            statement = "call.sitemap(" + invocation + ");";
        } else if (returns.getKind() == TypeKind.VOID) {
            statement = invocation + ";" + (takesResponse ? "" : " call.noContent();");
        } else if (is(returns, "java.lang.String")) {
            statement = "call.text(" + invocation + ");";
        } else if (graph.types.erasure(returns).toString().startsWith(HTTP)) {
            graph.error(method, "a route cannot return " + graph.simple(returns) + ": take Response as a parameter and fill it");
            return;
        } else if (graph.types.erasure(returns).toString().equals("java.util.Optional")) {
            hints.add(argument(returns));
            statement = "call.json(" + invocation + ".orElseThrow(() -> new " + WEB + "NotFound(\"not found\")));";
        } else {
            hints.add(returns);
            statement = "call.json(" + invocation + ");";
        }
        out.append("        router.add(").append(HTTP).append("Method.").append(verb).append(", ").append(WiringWriter.quote(path))
                .append(", ").append(access(controller.typeElement, method, site + " " + shape, maxBody)).append("call -> {\n            ").append(statement).append("\n        });\n");
    }

    /** The access argument, and behind it the size of {@code @MaxBody} if there is one. */
    private String access(TypeElement type, ExecutableElement method, String route, long maxBody) {
        String access = access(type, method, route);
        if (maxBody == 0) return access;
        return (access.isEmpty() ? WEB + "Access.UNSAID, " : access) + maxBody + "L, ";
    }

    private long maxBody(ExecutableElement method, String verb, boolean reads) {
        AnnotationMirror limit = annotation(method, WEB + "MaxBody");
        if (limit == null) return 0;
        if (verb.equals("GET") || verb.equals("DELETE")) {
            graph.error(method, "@MaxBody does nothing here: " + verb + " has no body");
        } else if (!reads) {
            graph.error(method, "@MaxBody does nothing here: no parameter reads the body. Take an Upload, a Form, an InputStream or a class for JSON");
        }
        try {
            long bytes = Converters.SIZE.parse().apply(value(limit));
            if (bytes > 0) return bytes;
        } catch (RuntimeException unreadable) {
            // said below
        }
        graph.error(method, "@MaxBody is " + Converters.SIZE.expected() + ", not \"" + value(limit) + "\"");
        return 0;
    }

    /** The expression that supplies one parameter of a route, or null after reporting why there is none. */
    private String bind(VariableElement p, String verb, Set<String> variables, Set<String> unused, boolean[] body) {
        String name = p.getSimpleName().toString();
        TypeMirror t = p.asType();
        String raw = graph.types.erasure(t).toString();
        if (p.getAnnotation(Config.class) != null || p.getAnnotation(Default.class) != null) {
            graph.error(p, "@Config and @Default do nothing on a parameter of a route: the client sends this value. Take a setting in the constructor, "
                    + "and Optional for a value that may be missing");
            return null;
        }
        AnnotationMirror header = annotation(p, WEB + "Header");
        AnnotationMirror cookie = annotation(p, WEB + "Cookie");
        if (header != null || cookie != null) {
            String source = header != null ? "header" : "cookie";
            String key = WiringWriter.quote(value(header != null ? header : cookie));
            param(p, value(header != null ? header : cookie), source, is(t, "java.lang.String"));
            if (is(t, "java.lang.String")) return checked("call." + source + "(" + key + ")", t, p, name);
            if (raw.equals("java.util.Optional") && is(argument(t), "java.lang.String")) {
                return checked("call.optional" + Character.toUpperCase(source.charAt(0)) + source.substring(1) + "(" + key + ")", t, p, name);
            }
            graph.error(p, "@" + (header != null ? "Header" : "Cookie") + " binds a String or an Optional<String>");
            return null;
        }
        if (raw.equals(HTTP + "Request")) return "call.request()";
        if (raw.equals(HTTP + "Response")) return "call.response()";
        if (raw.equals(WEB + "Client")) return "call.client()";
        if (raw.equals("java.io.InputStream")) {
            if (verb.equals("GET") || verb.equals("DELETE")) graph.error(p, verb + " has no body to read");
            if (body[0]) graph.error(p, "only one parameter can be the body");
            body[0] = true;
            param(p, name, "stream", true);
            return "call.stream()";
        }
        boolean upload = raw.equals(WEB + "Upload");
        boolean uploads = raw.equals("java.util.List") && is(argument(t), WEB + "Upload");
        boolean optionalUpload = raw.equals("java.util.Optional") && is(argument(t), WEB + "Upload");
        if (raw.equals(WEB + "Form") || upload || uploads || optionalUpload) {
            if (verb.equals("GET") || verb.equals("DELETE")) graph.error(p, verb + " has no body to read a form from");
            param(p, name, upload || optionalUpload ? "file" : uploads ? "files" : "form", upload);
            if (upload) return "call.upload(" + WiringWriter.quote(name) + ")";
            if (uploads) return "call.form().files(" + WiringWriter.quote(name) + ")";
            if (optionalUpload) return "call.form().file(" + WiringWriter.quote(name) + ")";
            return "call.form()";
        }
        if (raw.equals(WEB + "Input")) {
            if (verb.equals("GET") || verb.equals("DELETE")) graph.error(p, verb + " has no body to read a form from");
            if (!(argument(t) instanceof DeclaredType record)) {
                graph.error(p, "say which record the form is read into: Input<MyForm>");
                return null;
            }
            param(p, name, "form", true);
            String method = validators.form(record, p, this::scalar);
            return method == null ? null : method + "(call)";
        }
        if (variables.contains(name)) {
            unused.remove(name);
            String converter = scalar(t);
            if (converter == null) graph.error(p, "a path variable must be a String, number, boolean, enum, UUID or Duration");
            param(p, name, "path", true);
            return checked("call.path(" + WiringWriter.quote(name) + ", " + converter + ".parse())", t, p, name);
        }
        Node resolver = resolvers.get(raw);
        if (resolver != null) return resolver.field + ".resolve(call)";
        if (scalar(t) != null) {
            param(p, name, "query", true);
            return checked("call.query(" + WiringWriter.quote(name) + ", " + scalar(t) + ".parse())", t, p, name);
        }
        if ((raw.equals("java.util.Optional") || raw.equals("java.util.List")) && scalar(argument(t)) != null) param(p, name, "query", false);
        if (raw.equals("java.util.Optional") && scalar(argument(t)) != null) {
            return checked("call.optionalQuery(" + WiringWriter.quote(name) + ", " + scalar(argument(t)) + ".parse())", t, p, name);
        }
        if (raw.equals("java.util.List") && scalar(argument(t)) != null) {
            return checked("call.queryList(" + WiringWriter.quote(name) + ", " + scalar(argument(t)) + ".parse())", t, p, name);
        }
        if (verb.equals("GET") || verb.equals("DELETE")) {
            graph.error(p, "cannot bind " + graph.simple(t) + " " + name + ": " + verb + " has no body. Use a scalar, Optional or List "
                    + "for the query string, {" + name + "} in the path, or @Header");
        } else if (body[0]) {
            graph.error(p, "only one parameter can be the body");
        } else if (t.getKind() != TypeKind.DECLARED && t.getKind() != TypeKind.ARRAY) {
            graph.error(p, "cannot bind " + t);
        } else {
            body[0] = true;
            param(p, name, "body", true);
            hints.add(t);
            String read = "(" + writer.type(t) + ") call.body(" + typeExpression(t, p) + ")";
            String check = validators.lambda(t, p, "");
            return check == null ? read : "call.<" + writer.type(t) + ">valid(" + read + ", " + check + ")";
        }
        return null;
    }

    /** Adds the constraint check to a parameter that declares one. */
    private String checked(String expression, TypeMirror t, VariableElement p, String name) {
        if (!validators.constrained(t)) return expression;
        String check = validators.lambda(t, p, name);
        return check == null ? expression : "call.valid(" + expression + ", " + check + ")";
    }

    private String scalar(TypeMirror t) {
        if (t == null) return null;
        if (is(t, "java.util.UUID")) return "io.github.b077as.summer.core.Converters.UUID_VALUE";
        // a file path taken from a URL is a traversal bug waiting to happen
        if (is(t, "java.nio.file.Path")) return null;
        return writer.converter(t);
    }

    private boolean is(TypeMirror t, String name) { return t != null && graph.types.erasure(t).toString().equals(name); }

    private static TypeMirror argument(TypeMirror t) {
        return t instanceof DeclaredType d && d.getTypeArguments().size() == 1 ? d.getTypeArguments().getFirst() : null;
    }

    /** A {@code java.lang.reflect.Type} for the body, built from class literals. */
    private String typeExpression(TypeMirror t, VariableElement at) {
        if (t instanceof DeclaredType d && d.asElement() instanceof TypeElement e) {
            if (!graph.canSee(e)) graph.error(at, e.getQualifiedName() + " is not visible to the generated wiring: make it public");
            if (e.getKind() == ElementKind.INTERFACE && e.getQualifiedName().toString().startsWith(HTTP)) {
                graph.error(at, "cannot bind " + e.getSimpleName());
            }
            if (d.getTypeArguments().isEmpty()) return e.getQualifiedName() + ".class";
            StringJoiner args = new StringJoiner(", ", WEB + "Call.type(" + e.getQualifiedName() + ".class, ", ")");
            for (TypeMirror a : d.getTypeArguments()) args.add(typeExpression(a, at));
            return args.toString();
        }
        if (t.getKind() == TypeKind.ARRAY) return graph.types.erasure(t) + ".class";
        graph.error(at, "a body type cannot use wildcards or type variables");
        return "null";
    }

    /** Route annotations on a class that is not a controller would be silently ignored. */
    static List<ExecutableElement> routesOutsideControllers(TypeElement type) {
        List<ExecutableElement> out = new ArrayList<>();
        if (!isController(type)) {
            for (ExecutableElement m : ElementFilter.methodsIn(type.getEnclosedElements())) if (isRoute(m)) out.add(m);
        }
        return out;
    }
}
