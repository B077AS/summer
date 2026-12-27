package io.github.b077as.summer.processor;

import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.TypeMirror;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** A node of the dependency graph. Identity semantics on purpose: the graph has back references. */
final class Node {
    enum Kind { COMPONENT, PROVIDE, CONFIG, ROUTER, JOBS, REPOSITORY }

    enum Scope { SINGLETON, LAZY, EACH, REQUEST }

    /** A condition decided at startup. */
    record Condition(String property, String is, String profile) { }

    enum Need { INSTANCE, PROVIDER, LIST, OPTIONAL, SETTINGS, EVENTS, VALUE }

    /** One constructor or factory parameter. */
    static final class Dep {
        final Need need;
        final TypeMirror target;
        final VariableElement at;
        final List<Node> resolved = new ArrayList<>();
        Value value;

        Dep(Need need, TypeMirror target, VariableElement at) {
            this.need = need;
            this.target = target;
            this.at = at;
        }
    }

    /** A {@code @Config} parameter. */
    static final class Value {
        final String prefix;
        final TypeMirror type;
        final String otherwise;
        final VariableElement at;
        String field;

        Value(String prefix, TypeMirror type, String otherwise, VariableElement at) {
            this.prefix = prefix;
            this.type = type;
            this.otherwise = otherwise;
            this.at = at;
        }
    }

    Kind kind;
    Scope scope = Scope.SINGLETON;
    Element element;
    TypeMirror type;
    TypeElement typeElement;
    String name;
    String configPrefix;
    int order;
    ExecutableElement callable;
    Node module;
    final List<TypeMirror> missing = new ArrayList<>();
    final Set<Condition> conditions = new LinkedHashSet<>();
    final List<Dep> deps = new ArrayList<>();
    final List<ExecutableElement> starts = new ArrayList<>();
    final List<ExecutableElement> stops = new ArrayList<>();
    final List<ExecutableElement> listeners = new ArrayList<>();
    /** For the job runner: what it registers. */
    final List<ScheduledJobs.Found> jobs = new ArrayList<>();
    /** For the job runner: the components that say which days are off. */
    final List<Node> daysOff = new ArrayList<>();
    /** For the router: the controllers whose routes it serves. For the job runner: the components with jobs. */
    final List<Node> controllers = new ArrayList<>();
    /** For the router: what its registrations call besides the controllers, so built before it. */
    final List<Node> before = new ArrayList<>();
    /** For the router: resolvers by the erased name of the type they supply. */
    final java.util.Map<String, Node> resolvers = new java.util.TreeMap<>();
    String field;
    /** For a further database's pool or {@code Db}: its name. */
    String database;
    /** For the router of a further site: its name, and the server it is served by. */
    String site;
    Node server;
    /** For every router of an application with sites: their names. */
    final List<String> siteNames = new ArrayList<>();
    /** Methods a generated subclass runs in a transaction. */
    final List<ExecutableElement> transactional = new ArrayList<>();
    /** Methods whose results a generated subclass keeps, by name. */
    final java.util.Map<String, Caching.Cached> cached = new java.util.LinkedHashMap<>();
    /** Methods after which it forgets some. */
    final java.util.Map<ExecutableElement, List<Caching.Forgotten>> forgetting = new java.util.LinkedHashMap<>();

    boolean hasSubclass() { return !transactional.isEmpty() || !cached.isEmpty() || !forgetting.isEmpty(); }

    /** What the name of that subclass ends with. */
    String subclass() { return transactional.isEmpty() ? "_Cached" : "_Tx"; }

    /** For one of several Redis servers: its name. */
    String redis;

    /** True if the wiring holds a {@code Provider} for this component rather than the instance. */
    boolean deferred() { return scope != Scope.SINGLETON; }

    String describe() {
        return kind == Kind.PROVIDE ? name + "() in " + element.getEnclosingElement().getSimpleName() : typeElement.getSimpleName().toString();
    }
}
