package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.On;
import io.github.b077as.summer.scheduler.Job;
import io.github.b077as.summer.core.Order;
import io.github.b077as.summer.core.PerRequest;
import io.github.b077as.summer.core.Provide;
import io.github.b077as.summer.core.Shared;
import io.github.b077as.summer.core.PostInit;
import io.github.b077as.summer.core.PreDispose;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.core.When;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/** Turns annotated types into components, resolves every dependency and orders them. */
final class Graph {
    private static final String CORE = "io.github.b077as.summer.core.";

    final ProcessingEnvironment env;
    /** The {@code @Row} records, to be registered with {@code Db}. */
    final java.util.Set<TypeElement> rows = new java.util.TreeSet<>(java.util.Comparator.comparing(t -> t.getQualifiedName().toString()));
    /** Every {@code @View}, to be registered for use outside a request. */
    final java.util.Set<TypeElement> views = new java.util.TreeSet<>(java.util.Comparator.comparing(t -> t.getQualifiedName().toString()));
    final Types types;
    final Elements elements;
    final TypeElement app;
    final List<Node> components = new ArrayList<>();
    final List<Node> ordered = new ArrayList<>();
    final List<Node.Value> values = new ArrayList<>();
    private final Map<TypeElement, Node> configNodes = new HashMap<>();
    /** Types beside the components that the wiring is written from: it is out of date when one changes. */
    final Set<TypeElement> read = new LinkedHashSet<>();
    /** The events that go to the other servers too. */
    final Set<TypeElement> shared = new LinkedHashSet<>();
    private boolean failed;

    Graph(ProcessingEnvironment env, TypeElement app) {
        this.env = env;
        this.types = env.getTypeUtils();
        this.elements = env.getElementUtils();
        this.app = app;
        this.entities = new Entities(env);
        this.repositories = new Repos(env, entities);
    }

    final Entities entities;
    final Repos repositories;
    private final Map<TypeElement, Node> repoNodes = new HashMap<>();

    boolean failed() { return failed || entities.failed; }

    void error(Element at, String message) {
        failed = true;
        env.getMessager().printMessage(Diagnostic.Kind.ERROR, message, at);
    }

    void build(List<TypeElement> found) {
        Set<TypeElement> all = new LinkedHashSet<>(found);
        for (TypeElement t : found) imports(t, all);
        for (TypeElement t : all) declare(t);
        applyMissing();
        databases();
        redisServers();
        router();   // before resolving: something may ask for the Handler it provides
        jobs();     // last: its node starts after every component has, and stops first
        for (Node b : List.copyOf(components)) if (b.database == null && b.redis == null) resolve(b);
        if (!failed) sort();
    }

    /** What to say when the application has routes and neither a server nor anything of its own that takes them; or null. */
    String unserved() {
        Node router = components.stream().filter(n -> n.kind == Node.Kind.ROUTER && n.site == null).findFirst().orElse(null);
        if (router == null) return null;
        TypeElement server = elements.getTypeElement("io.github.b077as.summer.starter.WebServer");
        if (server != null && !candidates(server.asType()).isEmpty()) return null;
        for (Node n : components) for (Node.Dep d : n.deps) if (d.resolved.contains(router)) return null;
        String first = router.controllers.stream().filter(n -> Routes.isEndpoint(n.typeElement)).findFirst().orElseThrow().typeElement.getSimpleName().toString();
        return "nothing serves the routes of " + first + ": add @Use(ServerModule.class), from summer-starter";
    }

    /** What every page may show. */
    List<Node> everyPage() {
        return components.stream().filter(n -> (n.kind == Node.Kind.COMPONENT || n.kind == Node.Kind.CONFIG) && PageCompiler.everyPage(n.typeElement) != null).toList();
    }

    /** The component that knows what the pages have in common, or null without {@code Pages}. */
    Node pages() {
        return components.stream().filter(n -> n.kind == Node.Kind.COMPONENT && n.typeElement.getQualifiedName().contentEquals(PageCompiler.PACKAGE + "PageViews"))
                .findFirst().orElse(null);
    }

    /** Whether something of this type is part of the application. */
    boolean has(String type) {
        TypeElement t = elements.getTypeElement(type);
        return t != null && !candidates(t.asType()).isEmpty();
    }

    // ------------------------------------------------------------------ discovery

    private void imports(TypeElement from, Set<TypeElement> into) {
        if (from.getAnnotation(Use.class) == null) return;
        for (TypeMirror t : classValues(from, "Use", "value")) {
            if (!(t instanceof DeclaredType d) || !(d.asElement() instanceof TypeElement e)) {
                error(from, "@Use: cannot find " + t + ". Is the library on the class path (and, with modules, required)?");
                continue;
            }
            boolean usable = e.getAnnotation(Component.class) != null || e.getAnnotation(Config.class) != null || Routes.isEndpoint(e)
                    || e.getAnnotation(Job.class) != null || PageCompiler.everyPage(e) != null
                    || e.getAnnotation(io.github.b077as.summer.core.Module.class) != null || e.getAnnotation(Use.class) != null;
            if (!usable) error(from, "@Use: " + e.getQualifiedName() + " is not a @Component, @Module or @Config type");
            else if (into.add(e)) imports(e, into);
        }
    }

    private List<TypeMirror> classValues(Element on, String annotation, String attribute) {
        List<TypeMirror> out = new ArrayList<>();
        for (AnnotationMirror m : on.getAnnotationMirrors()) {
            if (!((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(CORE + annotation)) continue;
            m.getElementValues().forEach((k, v) -> {
                if (!k.getSimpleName().contentEquals(attribute)) return;
                if (v.getValue() instanceof List<?> list) {
                    for (Object item : list) if (((AnnotationValue) item).getValue() instanceof TypeMirror t) out.add(t);
                } else if (v.getValue() instanceof TypeMirror t) {
                    out.add(t);
                }
            });
        }
        return out;
    }

    private void declare(TypeElement t) {
        boolean config = t.getAnnotation(Config.class) != null;
        boolean component = t.getAnnotation(Component.class) != null || Routes.isEndpoint(t) || t.getAnnotation(Job.class) != null
                || !config && PageCompiler.everyPage(t) != null;
        boolean module = t.getAnnotation(io.github.b077as.summer.core.Module.class) != null;
        if (config) {
            if (component || module) error(t, "@Config types are bound from properties: they cannot also be a @Component or @Module");
            else configNode(t);
            return;
        }
        if (!component && Routes.hasCatch(t)) error(t, "@Catch methods belong in a @Controller or a @Component");
        if (!component && Routes.hasTopic(t)) error(t, "@Topic methods belong in a @Controller or a @Component");
        if (!component && !Routes.receiving(t).isEmpty()) error(t, "@Receive methods belong in a @Component or a JsonSocket");
        if (!component && !module) return;
        if (component && module) {
            error(t, "use @Component or @Module, not both");
            return;
        }
        if (!presentOnClassPath(t)) return;
        if (module && t.getAnnotation(PerRequest.class) != null) error(t, "a @Module is a singleton: put @PerRequest on its @Provide methods");

        List<ExecutableElement> provides = ElementFilter.methodsIn(t.getEnclosedElements()).stream()
                .filter(m -> m.getAnnotation(Provide.class) != null).toList();
        if (component && !provides.isEmpty()) error(t, "@Provide methods belong in a @Module, not in a @Component");
        boolean lifecycle = ElementFilter.methodsIn(t.getEnclosedElements()).stream()
                .anyMatch(m -> m.getAnnotation(PostInit.class) != null || m.getAnnotation(PreDispose.class) != null || m.getAnnotation(On.class) != null);
        boolean needsInstance = component || lifecycle || provides.stream().anyMatch(m -> !m.getModifiers().contains(Modifier.STATIC));

        Node self = null;
        if (needsInstance) {
            self = componentNode(t);
        } else {
            visible(t, t);
        }
        for (ExecutableElement m : provides) provideNode(t, m, self);
    }

    private Node componentNode(TypeElement t) {
        if (t.getKind() != ElementKind.CLASS && t.getKind() != ElementKind.RECORD) {
            error(t, "only classes and records can be components");
            return null;
        }
        if (t.getModifiers().contains(Modifier.ABSTRACT)) {
            error(t, "an abstract class cannot be created");
            return null;
        }
        if (!t.getTypeParameters().isEmpty()) {
            error(t, "a generic class cannot be a component: create it from a @Provide method with concrete types");
            return null;
        }
        if (t.getNestingKind().isNested() && !t.getModifiers().contains(Modifier.STATIC) && t.getKind() == ElementKind.CLASS) {
            error(t, "an inner class needs an outer instance: make it static");
            return null;
        }
        if (!visible(t, t)) return null;
        Node b = new Node();
        b.kind = Node.Kind.COMPONENT;
        b.element = t;
        b.typeElement = t;
        b.type = t.asType();
        b.name = decapitalize(t.getSimpleName().toString());
        b.callable = constructor(t);
        if (b.callable == null) return null;
        if (t.getAnnotation(PerRequest.class) != null) b.scope = Node.Scope.REQUEST;
        Order order = t.getAnnotation(Order.class);
        if (order != null) b.order = order.value();
        conditions(t, b);
        lifecycle(b, t);
        transactional(b, t);
        Caching.find(this, b, t);
        components.add(b);
        return b;
    }

    /** The names in {@code @Tx(pool)}, and where one is. */
    final Map<String, String> pools = new LinkedHashMap<>();

    private void transactional(Node b, TypeElement t) {
        List<ExecutableElement> methods = Subclass.methods(env, t);
        if (methods.isEmpty()) return;
        if (t.getKind() != ElementKind.CLASS || t.getModifiers().contains(Modifier.FINAL)) {
            error(t, "a class with @Tx methods cannot be final or a record: a subclass runs them in a transaction");
        }
        for (ExecutableElement m : methods) {
            var modifiers = m.getModifiers();
            if (modifiers.contains(Modifier.FINAL) || modifiers.contains(Modifier.STATIC) || modifiers.contains(Modifier.PRIVATE)) {
                error(m, "a @Tx method cannot be private, static or final: a subclass overrides it");
            } else if (!m.getTypeParameters().isEmpty()) {
                error(m, "a @Tx method cannot be generic");
            } else if (!modifiers.contains(Modifier.PUBLIC) && !samePackage(m) && !packageOf(m).equals(packageOf(t))) {
                error(m, "a @Tx method inherited from another package must be public");
            }
            if (m.getThrownTypes().stream().anyMatch(x -> x.toString().equals("java.lang.Throwable"))) error(m, "a @Tx method cannot throw Throwable");
        }
        for (ExecutableElement m : methods) {
            String pool = Subclass.pool(m);
            if (!pool.isEmpty()) pools.putIfAbsent(pool, t.getQualifiedName() + "." + m.getSimpleName() + ", @Tx(pool)");
        }
        b.transactional.addAll(methods);
    }

    /** The node behind a repository interface, made the first time something asks for it. */
    private Node repoNode(TypeElement t) {
        Node existing = repoNodes.get(t);
        if (existing != null) return existing;
        TypeElement database = elements.getTypeElement(Rows.DB);
        TypeMirror row = repositories.repoOf(t.asType()).getTypeArguments().stream().findFirst().orElse(null);
        String wanted = "";
        if (row instanceof DeclaredType d && d.asElement() instanceof TypeElement e && Annotations.has(e, Entities.TABLE)) {
            Entities.Entity entity = entities.of(e, t);
            if (entity != null) wanted = entity.db;
        }
        String in = wanted.isEmpty() ? null : wanted;
        List<Node> dbs = database == null ? List.of()
                : candidates(database.asType()).stream().filter(x -> java.util.Objects.equals(x.database, in)).toList();
        if (in != null && !databaseNames.contains(in)) return null;   // reported for the table
        if (dbs.size() != 1) {
            error(t, "nothing would run " + t.getSimpleName() + ": add @Use(Database.class)");
            return null;
        }
        if (!visible(t, t)) return null;
        Node b = new Node();
        b.kind = Node.Kind.REPOSITORY;
        b.element = t;
        b.typeElement = t;
        b.type = t.asType();
        b.name = decapitalize(t.getSimpleName().toString());
        Node.Dep db = new Node.Dep(Node.Need.INSTANCE, database.asType(), null);
        db.resolved.add(dbs.getFirst());
        b.deps.add(db);
        repoNodes.put(t, b);
        components.add(b);
        repositories.write(t, t);
        return b;
    }

    private void provideNode(TypeElement module, ExecutableElement m, Node self) {
        boolean isStatic = m.getModifiers().contains(Modifier.STATIC);
        if (!isStatic && self == null) return;   // the module could not be created: already reported
        if (!accessible(m, m, "@Provide method")) return;
        TypeMirror returns = m.getReturnType();
        if (returns.getKind() != TypeKind.DECLARED) {
            error(m, "@Provide must return an object, not " + returns);
            return;
        }
        if (!m.getTypeParameters().isEmpty()) {
            error(m, "a @Provide method cannot be generic");
            return;
        }
        if (!presentOnClassPath(m)) return;
        TypeElement type = (TypeElement) ((DeclaredType) returns).asElement();
        if (!visible(type, m)) return;
        if (type.getAnnotation(Config.class) != null) {
            error(m, type.getSimpleName() + " is a @Config type, so it is bound from properties and this method would never be called");
            return;
        }
        Provide provide = m.getAnnotation(Provide.class);
        Node b = new Node();
        b.kind = Node.Kind.PROVIDE;
        b.element = m;
        b.typeElement = type;
        b.type = returns;
        b.name = m.getSimpleName().toString();
        b.callable = m;
        b.module = isStatic ? null : self;
        boolean perRequest = m.getAnnotation(PerRequest.class) != null;
        if ((provide.each() ? 1 : 0) + (provide.lazy() ? 1 : 0) + (perRequest ? 1 : 0) > 1) {
            error(m, "choose one of each, lazy and @PerRequest");
        }
        b.scope = provide.each() ? Node.Scope.EACH : provide.lazy() ? Node.Scope.LAZY : perRequest ? Node.Scope.REQUEST : Node.Scope.SINGLETON;
        Order order = m.getAnnotation(Order.class);
        if (order != null) b.order = order.value();
        conditions(m, b);
        if (self != null) b.conditions.addAll(self.conditions);
        else conditions(module, b);
        lifecycle(b, type);
        if (!Subclass.methods(env, type).isEmpty()) {
            error(m, "@Tx on " + type.getSimpleName() + " needs it to be a @Component: what a @Provide method returns cannot be intercepted");
        }
        if (Caching.used(env, type)) {
            error(m, "@Cached and @Forgets on " + type.getSimpleName() + " need it to be a @Component: what a @Provide method returns cannot be intercepted");
        }
        components.add(b);
    }

    private boolean presentOnClassPath(Element e) {
        for (Element at = e; at != null && at.getKind() != ElementKind.PACKAGE; at = at.getEnclosingElement()) {
            When when = at.getAnnotation(When.class);
            if (when != null && !when.classPresent().isEmpty() && elements.getAllTypeElements(when.classPresent()).isEmpty()) return false;
        }
        return true;
    }

    private void conditions(Element e, Node b) {
        When when = e.getAnnotation(When.class);
        if (when == null) return;
        if (!when.property().isEmpty() || !when.profile().isEmpty()) {
            b.conditions.add(new Node.Condition(when.property(), when.is(), when.profile()));
        }
        if (when.property().isEmpty() && !when.is().isEmpty()) error(e, "@When(is = ...) needs property = ...");
        List<TypeMirror> missing = classValues(e, "When", "missing");
        b.missing.addAll(missing);
    }

    /** A {@code missing = X.class} default steps aside when anything else provides X. */
    private void applyMissing() {
        List<Node> dropped = new ArrayList<>();
        for (Node fallback : components) {
            for (Node other : components) {
                if (other == fallback || !other.missing.isEmpty()
                        || fallback.missing.stream().noneMatch(x -> types.isAssignable(other.type, types.erasure(x)))) continue;
                if (!other.conditions.isEmpty()) {
                    error(fallback.element, "@When(missing = ...) is decided at build time, but " + other.describe()
                            + " only exists under a startup condition");
                }
                dropped.add(fallback);
                break;
            }
        }
        components.removeAll(dropped);
        components.removeIf(b -> b.module != null && dropped.contains(b.module));
    }

    private Node configNode(TypeElement t) {
        Node existing = configNodes.get(t);
        if (existing != null) return existing;
        if (t.getAnnotation(When.class) != null) error(t, "@When is not supported on @Config types: make the values Optional instead");
        if (!visible(t, t)) return null;
        Node b = new Node();
        b.kind = Node.Kind.CONFIG;
        b.element = t;
        b.typeElement = t;
        b.type = t.asType();
        b.name = decapitalize(t.getSimpleName().toString());
        b.configPrefix = t.getAnnotation(Config.class).value();
        configNodes.put(t, b);
        components.add(b);
        return b;
    }

    // ------------------------------------------------------------------ members

    /** The only non-private constructor. */
    ExecutableElement constructor(TypeElement t) {
        List<ExecutableElement> usable = new ArrayList<>();
        for (ExecutableElement c : ElementFilter.constructorsIn(t.getEnclosedElements())) {
            if (c.getModifiers().contains(Modifier.PRIVATE) || takesBuilder(c)) continue;
            usable.add(c);
        }
        if (usable.size() != 1) {
            error(t, usable.isEmpty() ? "no constructor the wiring can call on " + t.getSimpleName()
                    : t.getSimpleName() + " has " + usable.size() + " constructors: make all but one private, or create it in a @Provide method");
            return null;
        }
        ExecutableElement c = usable.getFirst();
        if (lombokDidNotRun(t, c)) {
            error(t, t.getSimpleName() + " has Lombok constructor annotations but no generated constructor: list lombok FIRST in annotationProcessorPaths");
            return null;
        }
        // an implicit constructor takes the visibility of its class, which has already been checked
        if (elements.getOrigin(c) != Elements.Origin.MANDATED && !accessible(c, t, "constructor")) return null;
        return c;
    }

    private static boolean takesBuilder(ExecutableElement c) {
        if (c.getParameters().size() != 1) return false;
        String type = c.getParameters().getFirst().asType().toString();
        return type.endsWith("Builder<?,?>") || type.endsWith("Builder<?, ?>");
    }

    private boolean lombokDidNotRun(TypeElement t, ExecutableElement c) {
        if (elements.getOrigin(c) != Elements.Origin.MANDATED) return false;
        boolean annotated = t.getAnnotationMirrors().stream().map(m -> m.getAnnotationType().toString())
                .anyMatch(n -> n.equals("lombok.RequiredArgsConstructor") || n.equals("lombok.AllArgsConstructor")
                        || n.equals("lombok.Data") || n.equals("lombok.Value"));
        return annotated && ElementFilter.fieldsIn(t.getEnclosedElements()).stream()
                .anyMatch(f -> f.getModifiers().contains(Modifier.FINAL) && !f.getModifiers().contains(Modifier.STATIC));
    }

    private void lifecycle(Node b, TypeElement type) {
        Set<String> seen = new LinkedHashSet<>();
        for (TypeElement t : lineage(type)) {
            for (ExecutableElement m : ElementFilter.methodsIn(t.getEnclosedElements())) {
                boolean start = m.getAnnotation(PostInit.class) != null;
                boolean stop = m.getAnnotation(PreDispose.class) != null;
                boolean on = m.getAnnotation(On.class) != null;
                if (!start && !stop && !on) continue;
                if (!seen.add(m.getSimpleName() + "(" + (on && !m.getParameters().isEmpty() ? m.getParameters().getFirst().asType() : "") + ")")) continue;
                if (!accessible(m, m, "lifecycle method")) continue;
                if (m.getModifiers().contains(Modifier.STATIC)) error(m, "a lifecycle method cannot be static");
                if (on) {
                    TypeMirror event = m.getParameters().size() == 1 ? m.getParameters().getFirst().asType() : null;
                    if (event == null || event.getKind() != TypeKind.DECLARED || !((DeclaredType) event).getTypeArguments().isEmpty()) {
                        error(m, "@On takes exactly one parameter: a non-generic event type");
                    } else if (b.scope != Node.Scope.SINGLETON) {
                        error(m, "@On needs a singleton: a lazy, each or per-request component may not exist when the event happens");
                    } else if (visible((TypeElement) ((DeclaredType) event).asElement(), m)) {
                        b.listeners.add(m);
                    }
                    continue;
                }
                if (!m.getParameters().isEmpty()) error(m, "@PostInit and @PreDispose methods take no parameters");
                else if (b.scope == Node.Scope.EACH) error(m, "the container does not track 'each' instances, so it cannot start or stop them");
                else if (start && b.scope == Node.Scope.REQUEST) error(m, "@PostInit is not called on per-request components: use the constructor");
                else (start ? b.starts : b.stops).add(m);
            }
        }
    }

    /** The type, its superclasses without {@code Object}, then every interface they have. */
    static List<TypeElement> lineage(TypeElement type) {
        List<TypeElement> out = new ArrayList<>();
        for (TypeElement t = type; t != null && !t.getQualifiedName().contentEquals("java.lang.Object"); ) {
            out.add(t);
            t = t.getSuperclass() instanceof DeclaredType parent ? (TypeElement) parent.asElement() : null;
        }
        for (int i = 0; i < out.size(); i++) {
            for (TypeMirror t : out.get(i).getInterfaces()) {
                if (t instanceof DeclaredType d && d.asElement() instanceof TypeElement e && !out.contains(e)) out.add(e);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ visibility

    private PackageElement packageOf(Element e) { return elements.getPackageOf(e); }

    boolean samePackage(Element e) { return packageOf(e).getQualifiedName().equals(packageOf(app).getQualifiedName()); }

    /** True if the generated class can name the type. */
    boolean canSee(TypeElement t) {
        for (Element e = t; e instanceof TypeElement; e = e.getEnclosingElement()) {
            if (e.getModifiers().contains(Modifier.PRIVATE)) return false;
            if (!e.getModifiers().contains(Modifier.PUBLIC) && !samePackage(e)) return false;
        }
        return true;
    }

    /** Collects the {@code @Shared} events: those among {@code own}, the application's types, and those of libraries that are listened to. */
    void shared(List<TypeElement> own) {
        List<ExecutableElement> listeners = ordered.stream().flatMap(n -> n.listeners.stream()).toList();
        for (TypeElement t : own) {
            if (t.getAnnotation(Shared.class) == null || t.getModifiers().contains(Modifier.ABSTRACT) || !t.getTypeParameters().isEmpty()) continue;
            if (listeners.stream().noneMatch(m -> types.isAssignable(t.asType(), m.getParameters().getFirst().asType()))) {
                error(t, "@Shared would do nothing: no @On method takes a " + t.getSimpleName());
            } else if (visible(t, t)) {
                shared.add(t);
            }
        }
        for (ExecutableElement m : listeners) {
            TypeElement event = (TypeElement) ((DeclaredType) m.getParameters().getFirst().asType()).asElement();
            if (event.getAnnotation(Shared.class) != null) shared.add(event);
        }
        if (!shared.isEmpty() && elements.getTypeElement("io.github.b077as.json.Json77") == null) {
            error(shared.iterator().next(), "@Shared needs json77, which comes with summer-web (with modules: requires io.github.b077as.json)");
        }
    }

    private boolean visible(TypeElement t, Element at) {
        if (canSee(t)) return true;
        error(at, t.getQualifiedName() + " is not visible from " + app.getSimpleName() + "Wiring: make it public, or move it to the package of "
                + app.getSimpleName());
        return false;
    }

    /** The generated code passes on an {@code Exception}, not a {@code Throwable}. */
    boolean throwsMore(ExecutableElement m) {
        return m.getThrownTypes().stream().anyMatch(x -> List.of("java.lang.Exception", "java.lang.Error").stream()
                .noneMatch(known -> types.isAssignable(x, elements.getTypeElement(known).asType())));
    }

    private boolean accessible(Element member, Element at, String what) {
        if (member instanceof ExecutableElement m && throwsMore(m)) {
            error(at, "the " + what + " " + member + " cannot throw Throwable: say Exception");
            return false;
        }
        if (!member.getModifiers().contains(Modifier.PRIVATE) && (member.getModifiers().contains(Modifier.PUBLIC) || samePackage(member))) return true;
        error(at, "the " + what + " " + member + " is not visible from " + app.getSimpleName() + "Wiring: make it public");
        return false;
    }

    // ------------------------------------------------------------------ further databases

    private static final String DATA = Rows.PACKAGE;
    private final Set<String> databaseNames = new LinkedHashSet<>();

    /** {@code @Databases}: a pool and a {@code Db} more for each name, set up by {@code db.<name>.*}. */
    private void databases() {
        AnnotationMirror declared = Annotations.find(app, DATA + "Databases");
        if (declared != null) {
            for (String name : Annotations.strings(declared, "value")) {
                if (!name.matches("[a-z][a-z0-9]*") || Set.of("url", "user", "password", "pool", "pools", "query", "schema", "changes", "pending", "db", "memory", "database").contains(name)) {
                    error(app, "@Databases: \"" + name + "\" is not a name for a database: lower case letters and digits, and not a db.* property, memory or database");
                } else if (!databaseNames.add(name)) {
                    error(app, "@Databases names " + name + " twice");
                }
            }
        }
        for (TypeElement table : repositories.tables) {
            Entities.Entity e = entities.of(table, table);
            if (e != null && !e.db.isEmpty() && !databaseNames.contains(e.db)) {
                error(table, "there is no database \"" + e.db + "\": add @Databases(\"" + e.db + "\") to the application");
            }
        }
        if (databaseNames.isEmpty()) return;
        TypeElement pool = elements.getTypeElement(DATA + "Pool");
        TypeElement db = elements.getTypeElement(Rows.DB);
        List<Node> mainPool = pool == null ? List.of() : candidates(pool.asType());
        if (mainPool.size() != 1) {
            error(app, "@Databases adds to the main database: add @Use(Database.class)");
            return;
        }
        for (String name : databaseNames) {
            Node own = database(pool, name, name + "Pool", mainPool.getFirst());
            database(db, name, name + "Db", own);
        }
    }

    private Node database(TypeElement type, String database, String name, Node pool) {
        Node b = further(type, name, "db", database, pool);
        b.database = database;
        return b;
    }

    private static final String REDIS = "io.github.b077as.summer.redis.";

    /** {@code @RedisServers}: one more {@code Redis} for each name, set up by {@code redis.<name>.*}. */
    private void redisServers() {
        AnnotationMirror declared = Annotations.find(app, REDIS + "RedisServers");
        if (declared == null) return;
        TypeElement redis = elements.getTypeElement(REDIS + "Redis");
        if (candidates(redis.asType()).size() != 1) {
            error(app, "@RedisServers adds to the main Redis: add @Use(Redis.class)");
            return;
        }
        Set<String> names = new LinkedHashSet<>();
        for (String name : Annotations.strings(declared, "value")) {
            if (!name.matches("[a-z][a-z0-9]*") || Set.of("url", "user", "password", "timeout", "prefix", "sentinel", "redis", "memory", "database", "main").contains(name)) {
                error(app, "@RedisServers: \"" + name + "\" is not a name for a server: lower case letters and digits, and not a redis.* property, memory or database");
            } else if (databaseNames.contains(name)) {
                error(app, "@RedisServers: \"" + name + "\" is one of @Databases already, and a setting such as security.store has to tell them apart");
            } else if (!names.add(name)) {
                error(app, "@RedisServers names " + name + " twice");
            } else {
                further(redis, name + "Redis", "redis", name, null).redis = name;
            }
        }
    }

    /**
     * One more of what a module has one of, set up by {@code <settings>.<which>.*}.
     *
     * @param needs what it is given where it does not ask for a setting
     */
    private Node further(TypeElement type, String name, String settings, String which, Node needs) {
        Node b = new Node();
        b.kind = Node.Kind.COMPONENT;
        b.element = app;
        b.typeElement = type;
        b.type = type.asType();
        b.name = name;
        b.callable = constructor(type);
        for (VariableElement p : b.callable.getParameters()) {
            Config config = p.getAnnotation(Config.class);
            Node.Dep d;
            if (config == null) {
                d = new Node.Dep(Node.Need.INSTANCE, p.asType(), p);
                d.resolved.add(needs);
            } else {
                Default otherwise = p.getAnnotation(Default.class);
                String fallback = otherwise == null ? null : otherwise.value().replaceFirst("^db/", "db/" + which + "/");
                d = new Node.Dep(Node.Need.VALUE, p.asType(), p);
                d.value = new Node.Value(config.value().replaceFirst("^" + settings + "\\.", settings + "." + which + "."), p.asType(), fallback, p);
                values.add(d.value);
            }
            b.deps.add(d);
        }
        lifecycle(b, type);
        components.add(b);
        return b;
    }

    /** The one of several databases a parameter means, by its name; the main one for the framework and for the usual names. */
    private List<Node> whichDatabase(List<Node> found, Node consumer, VariableElement p) {
        if (found.stream().noneMatch(x -> x.database != null)) return found;
        String name = p.getSimpleName().toString();
        List<Node> named = found.stream().filter(x -> x.database != null && (name.equals(x.database) || name.equals(x.database + "Db")
                || name.equals(x.database + "Pool") || name.equals(x.database + "DataSource"))).toList();
        if (!named.isEmpty()) return new ArrayList<>(named);
        if (ofSummer(consumer) || Set.of("db", "database", "pool", "dataSource", "source").contains(name)) {
            return new ArrayList<>(found.stream().filter(x -> x.database == null).toList());
        }
        return found;
    }

    /** The one of several Redis servers a parameter means, in the same way. */
    private List<Node> whichRedis(List<Node> found, Node consumer, VariableElement p) {
        if (found.stream().noneMatch(x -> x.redis != null)) return found;
        String name = p.getSimpleName().toString();
        List<Node> named = found.stream().filter(x -> x.redis != null && (name.equals(x.redis) || name.equals(x.redis + "Redis"))).toList();
        if (!named.isEmpty()) return new ArrayList<>(named);
        if (ofSummer(consumer) || name.equals("redis")) return new ArrayList<>(found.stream().filter(x -> x.redis == null).toList());
        return found;
    }

    /** For a {@code @Provide} method, whose code it is, not what it returns. */
    private static boolean ofSummer(Node consumer) {
        Element written = consumer.kind == Node.Kind.PROVIDE ? consumer.element.getEnclosingElement() : consumer.typeElement;
        return written instanceof TypeElement t && t.getQualifiedName().toString().startsWith("io.github.b077as.summer.");
    }

    // ------------------------------------------------------------------ routes
    /** The application's STOMP endpoint, if it has one: where {@code @Topic} methods are registered. */
    Node stomp;
    /** Whether something enforces what routes say about their callers. */
    boolean guarded;


    /** If there are jobs, adds the {@code JobRunner} that lists and starts them. */
    private void jobs() {
        TypeElement runner = elements.getTypeElement(ScheduledJobs.PACKAGE + "JobRunner");
        TypeElement engine = elements.getTypeElement(ScheduledJobs.PACKAGE + "Jobs");
        Node node = new Node();
        Map<String, ScheduledJobs.Found> names = new HashMap<>();
        for (Node n : components) {
            if (n.kind != Node.Kind.COMPONENT) continue;
            List<ScheduledJobs.Found> found = ScheduledJobs.of(this, n);
            if (found.isEmpty()) continue;
            if (n.scope != Node.Scope.SINGLETON) error(n.element, "a component with jobs is a singleton");
            for (ScheduledJobs.Found job : found) {
                if (names.put(job.name(), job) != null) {
                    error(job.method() == null ? n.element : job.method(), "two jobs are named " + job.name() + ": give one a @Job(\"...\") name");
                }
            }
            node.controllers.add(n);
            node.jobs.addAll(found);
        }
        if (node.jobs.isEmpty()) return;
        Map<String, Node> daysOff = new HashMap<>();
        for (Node n : components) {
            if (!ScheduledJobs.isDaysOff(this, n)) continue;
            if (n.scope != Node.Scope.SINGLETON) error(n.element, "days off are a singleton");
            if (daysOff.put(ScheduledJobs.daysOffName(n.typeElement), n) != null) error(n.element, "two days off are named " + ScheduledJobs.daysOffName(n.typeElement));
            node.daysOff.add(n);
            if (!node.controllers.contains(n)) node.controllers.add(n);
        }
        List<Node> engines = engine == null ? List.of() : candidates(engine.asType());
        if (engines.size() != 1) {
            error(node.controllers.getFirst().element, "nothing would run these jobs: add @Use(Scheduler.class)");
            return;
        }
        node.kind = Node.Kind.JOBS;
        node.element = app;
        node.typeElement = runner;
        node.type = runner.asType();
        node.name = "jobRunner";
        Node.Dep dep = new Node.Dep(Node.Need.INSTANCE, engine.asType(), null);
        dep.resolved.add(engines.getFirst());
        node.deps.add(dep);
        components.add(node);
    }

    /** If there are controllers, adds the {@code Router} that serves them: the application's {@code Handler}. */
    private void router() {
        List<Node> controllers = new ArrayList<>();
        for (Node n : components) {
            if (n.kind != Node.Kind.COMPONENT) continue;
            for (ExecutableElement stray : Routes.routesOutsideControllers(n.typeElement)) {
                error(stray, "route annotations only work in a @Controller");
            }
            boolean controller = Routes.isEndpoint(n.typeElement);
            boolean topics = Routes.hasTopic(n.typeElement);
            if (!controller && !topics && !Routes.hasCatch(n.typeElement)) continue;
            if (n.scope != Node.Scope.SINGLETON) {
                error(n.element, (controller ? "a @Controller" : "a component with @Catch methods") + " is a singleton: take Provider<T> for per-request state");
            }
            controllers.add(n);
        }
        receivers(controllers);
        if (controllers.isEmpty()) {
            TypeElement guard = elements.getTypeElement(Routes.WEB + "Guard");
            if (guard != null) for (Node n : candidates(guard.asType())) {
                error(app, "the application has a Guard (" + n.describe() + ") and no @Controller: nothing would be protected");
            }
            return;
        }
        TypeElement broker = elements.getTypeElement(Routes.STOMP);
        List<Node> brokers = broker == null ? List.of() : controllers.stream().filter(n -> types.isAssignable(n.type, broker.asType())).toList();
        stomp = brokers.size() == 1 ? brokers.getFirst() : null;
        for (Node n : controllers) {
            if (Routes.hasTopic(n.typeElement) && stomp == null) {
                error(n.element, brokers.isEmpty() ? "@Topic needs a STOMP endpoint: add @Use(Stomp.class)"
                        : "the application has two STOMP endpoints: keep one");
            }
        }
        if (controllers.stream().noneMatch(n -> Routes.isEndpoint(n.typeElement))) {
            error(controllers.getFirst().element, "@Catch handles the errors of routes, and the application has no @Controller");
            return;
        }
        TypeElement type = elements.getTypeElement(Routes.ROUTER);
        TypeElement codec = elements.getTypeElement(Routes.WEB + "JsonCodec");
        TypeElement mapper = elements.getTypeElement("io.github.b077as.json.Json77");
        TypeElement handler = elements.getTypeElement("io.github.b077as.summer.http.Handler");
        if (type == null || codec == null || mapper == null || handler == null) {
            error(controllers.getFirst().element, "@Controller needs summer-web on the class path (with modules: requires io.github.b077as.summer.web)");
            return;
        }
        Map<String, List<TypeElement>> sites = sites();
        List<Node> main = new ArrayList<>();
        for (Node n : controllers) {
            String site = siteOf(n.typeElement);
            if (site.isEmpty()) {
                main.add(n);
                continue;
            }
            if (!sites.containsKey(site)) error(n.element, "there is no site \"" + site + "\": add @Site(\"" + site + "\") to the application");
            if (Routes.hasTopic(n.typeElement) || broker != null && types.isAssignable(n.type, broker.asType())) {
                error(n.element, "STOMP and @Topic are served by the main site only");
            }
        }
        if (main.stream().noneMatch(n -> Routes.isEndpoint(n.typeElement))) {
            error(app, "no @Controller or @Socket is on the main site: a @Site is one more, beside it");
            return;
        }
        for (Node n : components) {
            if (types.isAssignable(n.type, handler.asType())) {
                error(n.element, "the application has @Controller routes and also the Handler " + n.describe() + ": keep one of the two");
            }
        }
        Node router = new Node();
        router.kind = Node.Kind.ROUTER;
        router.element = app;
        router.typeElement = type;
        router.type = type.asType();
        router.name = "router";
        router.controllers.addAll(main);
        for (Node n : main) received.getOrDefault(n, List.of()).forEach(r -> router.before.add(r.holder()));
        if (pages() != null) router.before.add(pages());
        router.siteNames.addAll(sites.keySet());
        for (TypeElement wanted : List.of(codec, mapper)) {
            Node.Dep dep = new Node.Dep(Node.Need.OPTIONAL, wanted.asType(), null);
            List<Node> found = candidates(wanted.asType());
            if (found.size() > 1) error(found.get(1).element, "only one " + wanted.getSimpleName() + " component can be used for the routes");
            if (!found.isEmpty()) dep.resolved.add(found.getFirst());
            router.deps.add(dep);
        }
        for (String wanted : List.of("Filter", "BodyCodec")) {
            TypeElement element = elements.getTypeElement(Routes.WEB + wanted);
            Node.Dep dep = new Node.Dep(Node.Need.LIST, element.asType(), null);
            dep.resolved.addAll(candidates(element.asType()));
            dep.resolved.sort(Comparator.<Node>comparingInt(x -> x.order).thenComparing(x -> x.name));
            for (Node x : dep.resolved) {
                if (x.scope != Node.Scope.SINGLETON) error(x.element, "a " + wanted + " is a singleton");
            }
            router.deps.add(dep);
        }
        TypeElement guard = elements.getTypeElement(Routes.WEB + "Guard");
        Node.Dep guardDep = new Node.Dep(Node.Need.OPTIONAL, guard.asType(), null);
        List<Node> guards = candidates(guard.asType());
        if (guards.size() > 1) error(guards.get(1).element, "only one Guard component can protect the routes");
        if (!guards.isEmpty()) {
            Node first = guards.getFirst();
            guardDep.resolved.add(first);
            if (first.scope != Node.Scope.SINGLETON || !first.conditions.isEmpty()) {
                error(first.element, "a Guard is an unconditional singleton: a missing one would leave the routes open");
            }
        }
        guarded = !guards.isEmpty();
        if (!guarded && !elements.getAllTypeElements(Routes.SECURITY + "Security").isEmpty()) {
            error(app, "summer-security is on the class path and nothing uses it, so every route would be open: "
                    + "add @Use(Security.class), or remove the dependency");
        }
        router.deps.add(guardDep);
        resolvers(router);
        List<Node> routers = new ArrayList<>();
        for (var site : sites.entrySet()) {
            Node own = siteRouter(router, site.getKey(), site.getValue(), controllers);
            if (own != null) routers.add(own);
        }
        components.add(router);
        components.addAll(routers);
    }

    /** {@code @Site}, once or several times: each name and the library controllers it also serves. */
    private Map<String, List<TypeElement>> sites() {
        List<AnnotationMirror> declared = new ArrayList<>();
        AnnotationMirror one = Annotations.find(app, Routes.WEB + "Site");
        if (one != null) declared.add(one);
        AnnotationMirror several = Annotations.find(app, Routes.WEB + "Sites");
        if (several != null) {
            several.getElementValues().values().forEach(v -> {
                for (Object each : (List<?>) v.getValue()) declared.add((AnnotationMirror) ((AnnotationValue) each).getValue());
            });
        }
        Map<String, List<TypeElement>> out = new java.util.LinkedHashMap<>();
        for (AnnotationMirror m : declared) {
            String name = "";
            List<TypeElement> use = new ArrayList<>();
            for (var entry : m.getElementValues().entrySet()) {
                if (entry.getKey().getSimpleName().contentEquals("value")) name = String.valueOf(entry.getValue().getValue());
                else for (Object item : (List<?>) entry.getValue().getValue()) {
                    if (((AnnotationValue) item).getValue() instanceof DeclaredType d) use.add((TypeElement) d.asElement());
                }
            }
            if (!name.matches("[a-z][a-z0-9]*")) error(app, "@Site: \"" + name + "\" is not a name for a site: lower case letters and digits");
            else if (out.put(name, use) != null) error(app, "two @Site are named " + name);
        }
        return out;
    }

    private String siteOf(TypeElement controller) {
        for (String annotation : List.of(Routes.CONTROLLER, Routes.SOCKET)) {
            AnnotationMirror m = Annotations.find(controller, annotation);
            if (m == null) continue;
            for (var entry : m.getElementValues().entrySet()) {
                if (entry.getKey().getSimpleName().contentEquals("site")) return String.valueOf(entry.getValue().getValue());
            }
        }
        return "";
    }

    /** The router of one further site: the main one's filters, codecs and guard, and its own routes. */
    private Node siteRouter(Node main, String site, List<TypeElement> use, List<Node> controllers) {
        TypeElement server = elements.getTypeElement("io.github.b077as.summer.starter.WebServer");
        List<Node> servers = server == null ? List.of() : candidates(server.asType());
        if (servers.size() != 1) {
            error(app, "@Site needs a server: add @Use(ServerModule.class)");
            return null;
        }
        List<Node> own = new ArrayList<>(controllers.stream().filter(n -> siteOf(n.typeElement).equals(site)).toList());
        for (TypeElement wanted : use) {
            List<Node> found = controllers.stream().filter(n -> n.typeElement.equals(wanted) && Routes.isController(wanted)).toList();
            if (found.isEmpty()) error(app, "@Site(\"" + site + "\") use: " + wanted.getSimpleName() + " is not a @Controller of the application");
            else if (wanted.getQualifiedName().contentEquals(ApiSpec.PACKAGE + "ApiDocs")) {
                error(app, "@Site(\"" + site + "\") use: the API description is of the main site");
            } else {
                own.addAll(found);
            }
        }
        if (own.stream().noneMatch(n -> Routes.isEndpoint(n.typeElement))) {
            error(app, "@Site(\"" + site + "\") has nothing to serve: put site = \"" + site + "\" on a @Controller");
        }
        for (Node n : controllers) if (!Routes.isEndpoint(n.typeElement) && siteOf(n.typeElement).isEmpty()) own.add(n);   // @Catch components
        Node router = new Node();
        router.kind = Node.Kind.ROUTER;
        router.element = app;
        router.typeElement = main.typeElement;
        router.type = main.type;
        router.name = site + "Router";
        router.site = site;
        router.server = servers.getFirst();
        router.siteNames.addAll(main.siteNames);
        router.controllers.addAll(own);
        for (Node n : own) received.getOrDefault(n, List.of()).forEach(r -> router.before.add(r.holder()));
        router.resolvers.putAll(main.resolvers);
        for (Node.Dep dep : main.deps) {
            Node.Dep copy = new Node.Dep(dep.need, dep.target, dep.at);
            for (Node x : dep.resolved) {
                // a framework's controller that is also a filter (the login redirect) goes only where it is served
                boolean elsewhere = x.typeElement.getQualifiedName().toString().startsWith("io.github.b077as.summer.")
                        && Routes.isController(x.typeElement) && !own.contains(x);
                if (!elsewhere) copy.resolved.add(x);
            }
            router.deps.add(copy);
        }
        return router;
    }

    private void resolvers(Node router) {
        TypeElement resolver = elements.getTypeElement(Routes.WEB + "Resolver");
        for (Node n : components) {
            TypeMirror supplies = supplied(n.type, resolver);
            if (supplies == null) continue;
            if (n.scope != Node.Scope.SINGLETON || !n.conditions.isEmpty()) error(n.element, "a Resolver is an unconditional singleton");
            String type = types.erasure(supplies).toString();
            if (type.startsWith("java.lang.") || type.startsWith(Routes.HTTP)) error(n.element, "a Resolver cannot supply " + simple(supplies));
            Node previous = router.resolvers.put(type, n);
            if (previous != null) error(n.element, "two resolvers for " + simple(supplies) + ": " + previous.describe() + " and " + n.describe());
        }
    }

    /** A {@code @Receive} method and its component. */
    record Received(Node holder, ExecutableElement method) { }

    /** By the {@code JsonSocket} component they are for. */
    final Map<Node, List<Received>> received = new HashMap<>();

    /** Finds the socket of each {@code @Receive} method. */
    private void receivers(List<Node> controllers) {
        TypeElement json = elements.getTypeElement(Routes.JSON_SOCKET);
        if (json == null) return;
        List<Node> sockets = controllers.stream()
                .filter(n -> Routes.isSocket(n.typeElement) && types.isAssignable(types.erasure(n.type), types.erasure(json.asType()))).toList();
        for (Node n : components) {
            if (n.kind != Node.Kind.COMPONENT) continue;
            for (ExecutableElement method : Routes.receiving(n.typeElement)) {
                if (n.scope != Node.Scope.SINGLETON) error(n.element, "a component with @Receive methods is a singleton: take Provider<T> for other state");
                TypeMirror named = Routes.receiveOn(method);
                Node socket = null;
                if (named != null) {
                    socket = sockets.stream().filter(s -> types.isSameType(types.erasure(s.type), types.erasure(named))).findFirst().orElse(null);
                    if (socket == null) error(method, "@Receive on = " + simple(named) + ": that is not a @Socket of the application that extends JsonSocket");
                } else if (sockets.contains(n)) {
                    socket = n;
                } else if (sockets.size() == 1) {
                    socket = sockets.getFirst();
                } else {
                    error(method, sockets.isEmpty() ? "@Receive needs a socket: a @Socket class that extends JsonSocket"
                            : "the application has several JsonSockets: say which one with @Receive(value = \"...\", on = "
                                    + sockets.getFirst().typeElement.getSimpleName() + ".class)");
                }
                if (socket != null) received.computeIfAbsent(socket, k -> new ArrayList<>()).add(new Received(n, method));
            }
        }
    }

    /** The {@code T} of the {@code Resolver<T>}, or other generic parent, that {@code type} is, or null. */
    TypeMirror supplied(TypeMirror type, TypeElement resolver) {
        if (type instanceof DeclaredType d && d.asElement().equals(resolver)) {
            return d.getTypeArguments().isEmpty() ? null : d.getTypeArguments().getFirst();
        }
        for (TypeMirror parent : types.directSupertypes(type)) {
            TypeMirror found = supplied(parent, resolver);
            if (found != null) return found;
        }
        return null;
    }

    // ------------------------------------------------------------------ resolution

    private void resolve(Node b) {
        if (b.kind == Node.Kind.CONFIG || b.kind == Node.Kind.ROUTER || b.kind == Node.Kind.JOBS || b.kind == Node.Kind.REPOSITORY) return;
        for (VariableElement p : b.callable.getParameters()) {
            Node.Dep d = dependency(b, p);
            if (d != null) b.deps.add(d);
        }
    }

    private Node.Dep dependency(Node consumer, VariableElement p) {
        TypeMirror want = p.asType();
        Config config = p.getAnnotation(Config.class);
        if (config != null) {
            Node.Dep d = new Node.Dep(Node.Need.VALUE, want, p);
            Default otherwise = p.getAnnotation(Default.class);
            d.value = new Node.Value(config.value(), want, otherwise == null ? null : otherwise.value(), p);
            values.add(d.value);
            return d;
        }
        String raw = types.erasure(want).toString();
        if (raw.equals(CORE + "Settings")) return new Node.Dep(Node.Need.SETTINGS, want, p);
        if (raw.equals(CORE + "Events")) return new Node.Dep(Node.Need.EVENTS, want, p);

        List<Node> direct = candidates(want);
        Node.Need need = Node.Need.INSTANCE;
        TypeMirror target = want;
        if (direct.isEmpty()) {
            TypeMirror argument = typeArgument(want);
            if (argument != null) {
                if (raw.equals(CORE + "Provider")) need = Node.Need.PROVIDER;
                else if (raw.equals("java.util.List")) need = Node.Need.LIST;
                else if (raw.equals("java.util.Optional")) need = Node.Need.OPTIONAL;
                if (need != Node.Need.INSTANCE) {
                    target = argument;
                    direct = candidates(target);
                }
            }
        }
        if (need != Node.Need.LIST) direct = whichRedis(whichDatabase(direct, consumer, p), consumer, p);
        Node.Dep d = new Node.Dep(need, target, p);
        String who = consumer.describe() + "(" + simple(want) + " " + p.getSimpleName() + ")";

        if (need == Node.Need.LIST) {
            direct.sort(Comparator.<Node>comparingInt(x -> x.order).thenComparing(x -> x.name));
            d.resolved.addAll(direct);
            for (Node x : direct) requestRule(consumer, x, p, who);
            return d;
        }
        if (direct.isEmpty()) {
            if (need == Node.Need.OPTIONAL) return d;
            error(p, who + ": no component of type " + simple(target) + hint(target));
            return null;
        }
        Node chosen;
        if (direct.size() == 1) {
            chosen = direct.getFirst();
        } else {
            List<Node> named = direct.stream().filter(x -> x.name.contentEquals(p.getSimpleName())).toList();
            // Summer's own stores ask for a database they may not need: they say so at the start, if they do
            if (named.size() != 1 && need == Node.Need.OPTIONAL && ofSummer(consumer)
                    && types.erasure(target).toString().equals("javax.sql.DataSource")) return d;
            if (named.size() != 1) {
                StringJoiner names = new StringJoiner(", ");
                direct.forEach(x -> names.add(x.name));
                error(p, who + ": " + direct.size() + " components of type " + simple(target) + " (" + names + "); name the parameter after one of them");
                return null;
            }
            chosen = named.getFirst();
        }
        if (chosen == consumer && need != Node.Need.PROVIDER) {
            error(p, who + ": a constructor cannot receive the object it is building; take Provider<" + simple(target) + "> and call get() when you need it");
            return null;
        }
        d.resolved.add(chosen);
        if (need != Node.Need.PROVIDER) requestRule(consumer, chosen, p, who);
        if (need != Node.Need.OPTIONAL && !consumer.conditions.containsAll(chosen.conditions)) {
            error(p, who + ": " + chosen.describe() + " only exists under a startup condition: take Optional<" + simple(target)
                    + ">, or give this component the same @When");
        }
        return d;
    }

    private void requestRule(Node consumer, Node target, VariableElement at, String who) {
        if (target.scope == Node.Scope.REQUEST && consumer.scope != Node.Scope.REQUEST) {
            error(at, who + ": " + target.describe() + " is @PerRequest: take Provider<" + simple(target.type) + ">");
        }
    }

    private String hint(TypeMirror t) {
        String n = t.toString();
        if (t.getKind().isPrimitive() || n.matches("java\\.(lang\\.(String|Integer|Long|Double|Boolean)|time\\.Duration|nio\\.file\\.Path|net\\.URI)")) {
            return ". A setting is injected with @Config(\"the.key\") (with Lombok, add @Config to copyableAnnotations in lombok.config)";
        }
        return ". Is it missing @Component, or in a library that needs @Use?";
    }

    List<Node> candidates(TypeMirror want) {
        if (want.getKind() != TypeKind.DECLARED) return new ArrayList<>();
        if (((DeclaredType) want).asElement() instanceof TypeElement t && t.getAnnotation(Config.class) != null) {
            Node b = configNode(t);   // a library's @Config type is bound when something asks for it
            return b == null ? new ArrayList<>() : new ArrayList<>(List.of(b));
        }
        List<Node> out = new ArrayList<>();
        // the router of a further site is nobody's Handler: its server is told about it
        for (Node b : components) if (b.site == null && types.isAssignable(b.type, want)) out.add(b);
        if (out.isEmpty() && ((DeclaredType) want).asElement() instanceof TypeElement t && t.getKind() == ElementKind.INTERFACE
                && !t.getQualifiedName().contentEquals(Repos.REPO) && repositories.repoOf(want) != null) {
            Node b = repoNode(t);
            if (b != null) out.add(b);
        }
        return out;
    }

    static TypeMirror typeArgument(TypeMirror t) {
        if (!(t instanceof DeclaredType d) || d.getTypeArguments().size() != 1) return null;
        TypeMirror a = d.getTypeArguments().getFirst();
        if (a instanceof WildcardType w) return w.getExtendsBound();
        return a;
    }

    String simple(TypeMirror t) {
        if (!(t instanceof DeclaredType d)) return t.toString();
        String name = d.asElement().getSimpleName().toString();
        if (d.getTypeArguments().isEmpty()) return name;
        StringJoiner args = new StringJoiner(", ", "<", ">");
        d.getTypeArguments().forEach(a -> args.add(simple(a)));
        return name + args;
    }

    // ------------------------------------------------------------------ ordering

    private void sort() {
        Map<Node, Boolean> state = new HashMap<>();   // false: on the current path, true: done
        // Http.build() looks these up through Container.current instead of being injected with them: build them first
        // LogBridge first of all: what a constructor logs through java.util.logging has to arrive. And Redis: who was made first is
        // stopped last, and what @Forgets tells it while the application stops has to get there
        for (String name : List.of("io.github.b077as.summer.starter.LogBridge", "io.github.b077as.summer.client.Transport.Factory", Routes.WEB + "JsonCodec",
                "io.github.b077as.summer.redis.Redis")) {
            TypeElement lookedUp = elements.getTypeElement(name);
            if (lookedUp != null) for (Node b : candidates(lookedUp.asType())) visit(b, state, new ArrayDeque<>());
        }
        for (Node b : components) visit(b, state, new ArrayDeque<>());
    }

    private void visit(Node b, Map<Node, Boolean> state, Deque<Node> path) {
        Boolean s = state.get(b);
        if (Boolean.TRUE.equals(s)) return;
        if (s != null) {
            List<Node> cycle = new ArrayList<>(path);
            cycle = cycle.subList(cycle.indexOf(b), cycle.size());
            StringJoiner j = new StringJoiner(" -> ");
            cycle.forEach(x -> j.add(x.describe()));
            error(b.element, "dependency cycle: " + j + " -> " + b.describe());
            return;
        }
        state.put(b, false);
        path.addLast(b);
        if (b.module != null) visit(b.module, state, path);
        for (Node c : b.controllers) visit(c, state, path);
        for (Node c : b.before) visit(c, state, path);
        if (b.server != null) visit(b.server, state, path);
        for (Node c : b.resolvers.values()) visit(c, state, path);
        for (Node.Dep d : b.deps) {
            for (Node x : d.resolved) {
                // a Provider is only called later, so where it closes a loop it does not constrain the order
                if (d.need != Node.Need.PROVIDER || !reaches(x, b)) visit(x, state, path);
            }
        }
        path.removeLast();
        state.put(b, true);
        ordered.add(b);
    }

    private static boolean reaches(Node from, Node to) {
        Set<Node> seen = new LinkedHashSet<>();
        Deque<Node> todo = new ArrayDeque<>(List.of(from));
        while (!todo.isEmpty()) {
            Node b = todo.removeLast();
            if (b == to) return true;
            if (!seen.add(b)) continue;
            if (b.module != null) todo.add(b.module);
            if (b.server != null) todo.add(b.server);
            todo.addAll(b.controllers);
            todo.addAll(b.before);
            todo.addAll(b.resolvers.values());
            for (Node.Dep d : b.deps) todo.addAll(d.resolved);
        }
        return false;
    }

    static String decapitalize(String s) {
        if (s.length() > 1 && Character.isUpperCase(s.charAt(0)) && Character.isUpperCase(s.charAt(1))) return s;
        return Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }
}
