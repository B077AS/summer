package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.App;
import io.github.b077as.summer.core.Cached;
import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Forgets;
import io.github.b077as.summer.core.ForgetsEach;
import io.github.b077as.summer.core.On;
import io.github.b077as.summer.core.Provide;
import io.github.b077as.summer.core.Shared;
import io.github.b077as.summer.core.PostInit;
import io.github.b077as.summer.core.PreDispose;
import io.github.b077as.summer.core.Use;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.FilerException;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.io.Writer;
import java.lang.annotation.Annotation;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * Finds the application's components, checks the dependency graph and writes {@code <App>Wiring}. Every wiring mistake is a
 * compile error on the element that causes it.
 * <p>
 * An IDE may hand over only the files that changed. The names of everything seen before are therefore kept in
 * {@code META-INF/summer/index} in the output directory and reloaded, so a partial compile still wires the whole
 * application.
 */
@SupportedAnnotationTypes("*")   // a partial compile may contain no Summer annotation at all
public final class SummerProcessor extends AbstractProcessor {
    private static final String INDEX = "META-INF/summer/index";
    private boolean done;

    @Override public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }

    /** A record with an illegal component name ({@code wait}, {@code hashCode}, ...) has no accessor for it. */
    private static boolean rejected(java.util.Collection<? extends Element> elements) {
        for (Element e : elements) {
            if (!(e instanceof TypeElement t)) continue;
            if (t.getRecordComponents().stream().anyMatch(c -> c.getAccessor() == null)) return true;
            if (rejected(t.getEnclosedElements())) return true;
        }
        return false;
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        // javac has already said what is wrong with such a record, and reading it would only crash on top of that
        if (rejected(round.getRootElements())) return false;
        if (!round.processingOver()) {
            misplaced(round);
            unlimited(round);
            unreceived(round);
            unscheduled(round);
            idle(round);
            unshared(round);
            undone(round);
        }
        if (done || round.processingOver()) return false;
        Set<TypeElement> found = new LinkedHashSet<>();
        for (TypeElement t : everyPage(round)) found.add(t);
        for (Class<? extends Annotation> a : List.of(App.class, Component.class, io.github.b077as.summer.core.Module.class, Config.class, Use.class, Shared.class)) {
            for (Element e : round.getElementsAnnotatedWith(a)) {
                if (e instanceof TypeElement t) found.add(t);
            }
        }
        views(round);
        rows(round);
        saveDocs(round);
        for (String annotation : List.of(Routes.CONTROLLER, Routes.SOCKET, ScheduledJobs.PACKAGE + "Job", ApiSpec.PACKAGE + "DocsFor", Rows.ROW, PageCompiler.VIEW,
                Entities.TABLE)) {
            TypeElement endpoint = processingEnv.getElementUtils().getAllTypeElements(annotation).stream().findFirst().orElse(null);
            if (endpoint == null) continue;
            for (Element e : round.getElementsAnnotatedWith(endpoint)) {   // a @Job method is inside a component found above
                if (e instanceof TypeElement t) found.add(t);
            }
        }
        List<String> previous = looked ? List.of() : known();
        looked = true;
        boolean touched = !found.isEmpty();
        for (Element root : round.getRootElements()) {
            if (!(root instanceof TypeElement t)) continue;
            String name = t.getQualifiedName().toString();
            if (previous.stream().anyMatch(p -> p.equals(name) || p.startsWith(name + "."))) touched = true;
        }
        if (!touched) return false;
        done = true;

        for (String name : previous) {
            TypeElement t = typeNamed(name);
            if (t != null && isSummerType(t)) found.add(t);
        }
        Set<String> names = new TreeSet<>();
        for (TypeElement t : found) names.add(t.getQualifiedName().toString());
        Graph graph = wire(found);
        // of a build that failed nothing is known, so what was watched before still is
        if (graph != null && graph.failed()) names.addAll(previous);
        else if (graph != null) for (TypeElement t : graph.read) names.add(t.getQualifiedName().toString());
        writeIndex(names);
        return false;
    }

    /** Writes the wiring of the application among these types; null if there is none. */
    private Graph wire(Set<TypeElement> found) {
        List<TypeElement> apps = found.stream().filter(t -> t.getAnnotation(App.class) != null).toList();
        if (apps.isEmpty()) return null;   // a library: its classes are wired by whoever imports them
        if (apps.size() > 1) {
            for (TypeElement a : apps) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "only one @App is allowed in a compilation", a);
            }
            return null;
        }
        TypeElement app = apps.getFirst();
        Graph graph = new Graph(processingEnv, app);
        for (TypeElement t : found) {
            if (t.getAnnotationMirrors().stream().anyMatch(m -> m.getAnnotationType().toString().equals(Rows.ROW))) graph.rows.add(t);
        }
        for (TypeElement t : found) if (PageCompiler.viewAnnotation(t) != null) graph.views.add(t);
        List<TypeElement> sorted = new ArrayList<>(found);
        sorted.sort((a, b) -> a.getQualifiedName().toString().compareTo(b.getQualifiedName().toString()));   // deterministic output
        // every table of the application, whether or not a repository holds it: the schema is all of them
        for (TypeElement t : sorted) {
            if (Annotations.has(t, Entities.TABLE)) graph.repositories.register(graph.entities.of(t, t));
        }
        graph.build(sorted);
        graph.shared(sorted);
        if (!graph.views.isEmpty() && !graph.has(PageCompiler.PACKAGE + "PageFilter")) unscripted(graph);
        if (graph.pages() == null) for (Node n : graph.everyPage()) graph.error(n.element, "@EveryPage: nothing would give it to the pages: add @Use(Pages.class)");
        if (graph.failed()) return graph;

        WiringWriter writer = new WiringWriter(processingEnv, graph);
        String source = writer.write();
        if (graph.failed()) return graph;
        for (TypeElement table : graph.repositories.tables) graph.entities.write(graph.entities.of(table, table));
        for (TypeElement row : graph.repositories.rows) if (!Annotations.has(row, Rows.ROW)) Rows.compile(processingEnv, row);
        for (Node node : graph.ordered) {
            if (node.hasSubclass()) Subclass.write(graph, node, writer::type);
        }
        try {
            Set<TypeElement> from = new LinkedHashSet<>(sorted);
            from.addAll(graph.read);
            JavaFileObject file = processingEnv.getFiler().createSourceFile(writer.qualifiedName(), from.toArray(Element[]::new));
            try (Writer w = file.openWriter()) {
                w.write(source);
            }
            writer.writeHints();
            if (describesItsApi(graph)) {
                new ApiSpec(processingEnv, graph, writer.routes(), docs(), output()).write(writer.qualifiedName(), found);
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "cannot write the wiring: " + e.getMessage(), app);
        }
        return graph;
    }

    /** A template asks for the scripts that only {@code Pages} serves. */
    private void unscripted(Graph graph) {
        try {
            Path folder = output().resolve("templates");
            if (!Files.isDirectory(folder)) return;
            List<Path> all;
            try (var files = Files.walk(folder)) {
                all = files.filter(f -> f.toString().endsWith(".html")).sorted().toList();
            }
            for (Path f : all) {
                String text = Files.readString(f);
                for (String script : List.of("/summer/pages.js", "/summer/htmx.js")) {
                    if (!text.contains("\"" + script + "\"")) continue;
                    graph.error(graph.app, "nothing would serve " + script + ", which templates/" + folder.relativize(f).toString().replace('\\', '/')
                            + " loads: add @Use(Pages.class)");
                    return;
                }
            }
        } catch (IOException e) {
            graph.error(graph.app, "cannot read the templates: " + e.getMessage());
        }
    }

    /** Each {@code @View} gets its class in the round that declares it, so that the wiring can call it. */
    private void views(RoundEnvironment round) {
        TypeElement view = typeNamed(PageCompiler.VIEW);
        if (view == null) return;
        Set<TypeElement> everywhere = everyPage(round);
        // in a partial compile the others were seen before
        for (String name : known()) {
            TypeElement t = typeNamed(name);
            if (t != null && PageCompiler.everyPage(t) != null) everywhere.add(t);
        }
        Map<String, TypeElement> data = PageCompiler.everyPage(processingEnv, everywhere);
        for (Element e : round.getElementsAnnotatedWith(view)) {
            if (!(e instanceof TypeElement t)) continue;
            try {
                PageCompiler.compile(processingEnv, output(), t, data);
            } catch (IOException x) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "cannot compile the view: " + x.getMessage(), t);
            }
        }
    }

    private Set<TypeElement> everyPage(RoundEnvironment round) {
        Set<TypeElement> out = new LinkedHashSet<>();
        TypeElement annotation = typeNamed(PageCompiler.PACKAGE + "EveryPage");
        if (annotation != null) for (Element e : round.getElementsAnnotatedWith(annotation)) if (e instanceof TypeElement t) out.add(t);
        return out;
    }

    private void rows(RoundEnvironment round) {
        TypeElement row = typeNamed(Rows.ROW);
        if (row == null) return;
        for (Element e : round.getElementsAnnotatedWith(row)) {
            if (e instanceof TypeElement t) Rows.compile(processingEnv, t);
        }
    }

    private DocStore docs;

    private Path output() throws IOException {
        Path index = indexPath();   // <output>/META-INF/summer/index
        if (index == null) throw new IOException("the compiler does not write to a folder");
        return index.getParent().getParent().getParent();
    }

    private DocStore docs() throws IOException {
        if (docs == null) docs = new DocStore(processingEnv, output());
        return docs;
    }

    private boolean describesItsApi(Graph graph) {
        TypeElement serving = typeNamed(ApiSpec.PACKAGE + "ApiDocs");
        return serving != null && !graph.candidates(serving.asType()).isEmpty();
    }

    /**
     * Keeps the comments of what is compiled, in an application or a library that has summer-openapi: a later partial
     * compile, or another module, only sees class files.
     */
    private void saveDocs(RoundEnvironment round) {
        if (typeNamed(ApiSpec.PACKAGE + "OpenApi") == null) return;
        for (Element root : round.getRootElements()) {
            // generated code has nothing worth keeping
            if (!(root instanceof TypeElement t) || t.getSimpleName().toString().endsWith("Wiring")) continue;
            try {
                docs().save(t);
            } catch (IOException e) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING, "cannot keep the comments: " + e.getMessage(), t);
            }
        }
    }

    /** A security annotation or {@code @Limit} where no route would carry it protects nothing, so it must not compile. */
    private void misplaced(RoundEnvironment round) {
        for (String name : List.of("Public", "Allow", "Can", "Limit")) {
            TypeElement annotation = typeNamed(Routes.SECURITY + name);
            if (annotation == null) continue;
            for (Element e : round.getElementsAnnotatedWith(annotation)) {
                boolean onRoute = e instanceof ExecutableElement method
                        && (Routes.isRoute(method) && Routes.isController(method.getEnclosingElement()) || Routes.isTopic(method)
                        || Routes.isReceive(method));
                if (!onRoute && !(e instanceof TypeElement t && (Routes.isEndpoint(t) || !Routes.receiving(t).isEmpty()))) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "@" + name + " works on a @Controller, a @Socket, "
                            + "a route or a @Receive method; here it would protect nothing. In other code call "
                            + (name.equals("Limit") ? "RateLimiter.check" : "Auth.require(role)"), e);
                }
            }
        }
    }

    /** {@code @MaxBody} on something that takes no request. */
    private void unlimited(RoundEnvironment round) {
        TypeElement annotation = typeNamed(Routes.WEB + "MaxBody");
        if (annotation == null) return;
        for (Element e : round.getElementsAnnotatedWith(annotation)) {
            if (e instanceof ExecutableElement method && Routes.isRoute(method) && Routes.isController(method.getEnclosingElement())) continue;
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "@MaxBody works on a route of a @Controller; here it would limit nothing", e);
        }
    }

    /** A {@code @Receive} method nobody would ever call: only the methods a component declares itself are registered. */
    private void unreceived(RoundEnvironment round) {
        TypeElement annotation = typeNamed(Routes.RECEIVE);
        if (annotation == null) return;
        for (Element e : round.getElementsAnnotatedWith(annotation)) {
            if (e.getEnclosingElement() instanceof TypeElement owner && (owner.getModifiers().contains(Modifier.ABSTRACT) || !isSummerType(owner))) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "nothing would receive this: " + owner.getSimpleName()
                        + " is not a @Component or a @Socket of its own", e);
            }
        }
    }

    /** {@code @Query} and {@code @Tx} where nothing would act on them. */
    private void undone(RoundEnvironment round) {
        for (String name : List.of("Query", "Load")) {
            TypeElement annotation = typeNamed(Rows.PACKAGE + name);
            if (annotation == null) continue;
            for (Element e : round.getElementsAnnotatedWith(annotation)) {
                if (e.getEnclosingElement().getKind() != ElementKind.INTERFACE) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "@" + name + " goes on a method of an interface that extends Repo", e);
                }
            }
        }
        for (String name : List.of(Conversion.JSON, Conversion.AS)) {
            TypeElement annotation = typeNamed(name);
            if (annotation == null) continue;
            for (Element e : round.getElementsAnnotatedWith(annotation)) {
                // the parameters of a record's constructor have it from the components
                if (e.getKind() == ElementKind.PARAMETER && e.getEnclosingElement().getKind() == ElementKind.METHOD
                        && !Annotations.has(e.getEnclosingElement(), Rows.PACKAGE + "Query")) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "@" + annotation.getSimpleName() + " on a parameter is for a @Query", e);
                }
            }
        }
        for (Class<? extends Annotation> annotation : List.of(Cached.class, Forgets.class, ForgetsEach.class)) {
            Class<? extends Annotation> caching = annotation == ForgetsEach.class ? Forgets.class : annotation;
            for (Element e : round.getElementsAnnotatedWith(annotation)) {
                if (!(e.getEnclosingElement() instanceof TypeElement owner)) continue;
                if (e.getModifiers().contains(Modifier.ABSTRACT)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "nothing would act on @" + caching.getSimpleName()
                            + " here: write it on the component's method that implements this one", e);
                } else if (owner.getKind() != ElementKind.INTERFACE && !owner.getModifiers().contains(Modifier.ABSTRACT) && !intercepted(owner)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "nothing would act on @" + caching.getSimpleName() + " here: "
                            + owner.getSimpleName() + " is not a @Component", e);
                }
            }
        }
        TypeElement tx = typeNamed(Subclass.TX);
        if (tx == null) return;
        for (Element e : round.getElementsAnnotatedWith(tx)) {
            if (!(e.getEnclosingElement() instanceof TypeElement owner)) continue;
            if (e.getModifiers().contains(Modifier.ABSTRACT)) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "nothing would start a transaction here: write @Tx on the "
                        + "component's method that implements this one, or use Transaction.run around the call", e);
            } else if (owner.getKind() != ElementKind.INTERFACE && !owner.getModifiers().contains(Modifier.ABSTRACT) && !intercepted(owner)) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "nothing would start a transaction here: " + owner.getSimpleName()
                        + " is not a @Component. Use Transaction.run", e);
            }
        }
    }

    /** {@code @Shared} on a type that no event has as its class. */
    private void unshared(RoundEnvironment round) {
        for (Element e : round.getElementsAnnotatedWith(Shared.class)) {
            if (!(e instanceof TypeElement t)) continue;
            String why = t.getKind() != ElementKind.CLASS && t.getKind() != ElementKind.RECORD || t.getModifiers().contains(Modifier.ABSTRACT)
                    ? "stands on the class or record that is published: this is one that others extend"
                    : !t.getTypeParameters().isEmpty() ? "cannot stand on a generic type: the other servers would not know what to make of the JSON"
                    : t.getNestingKind().isNested() && !t.getModifiers().contains(Modifier.STATIC) ? "cannot stand on an inner class: make it static" : null;
            if (why != null) processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "@Shared " + why, e);
        }
    }

    /** A method nobody would call: its class is not one the graph looks at, or not one it looks for such methods in. */
    private void idle(RoundEnvironment round) {
        for (String verb : List.of("Get", "Post", "Put", "Patch", "Delete")) {
            idle(round, Routes.WEB + verb, "makes a route in a @Controller, and only for the class it is written in",
                    owner -> intercepted(owner) && owner.getAnnotation(io.github.b077as.summer.core.Module.class) == null);
        }
        for (String name : List.of(Routes.WEB + "Catch", Routes.TOPIC)) {
            idle(round, name, "methods belong in a @Controller or a @Component", SummerProcessor::isSummerType);
        }
        idle(round, Provide.class.getName(), "methods belong in a @Module", SummerProcessor::intercepted);
        for (Class<?> lifecycle : List.of(PostInit.class, PreDispose.class, On.class)) {
            // in any other class it may be right: a @Provide method can return one
            idle(round, lifecycle.getName(), "is for a component, and this class is not one", owner -> !isSummerType(owner) || intercepted(owner));
        }
    }

    /** @param known an owner that is right, or that the graph reports */
    private void idle(RoundEnvironment round, String name, String message, Predicate<TypeElement> known) {
        TypeElement annotation = typeNamed(name);
        if (annotation == null) return;
        for (Element e : round.getElementsAnnotatedWith(annotation)) {
            if (e.getEnclosingElement() instanceof TypeElement owner && !known.test(owner)) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "@" + annotation.getSimpleName() + " " + message, e);
            }
        }
    }

    /** A schedule on a class that is not a component would never run. An abstract class or an interface hands it to its subclasses. */
    private void unscheduled(RoundEnvironment round) {
        for (Class<? extends Annotation> schedule : ScheduledJobs.SCHEDULES) {
            TypeElement annotation = typeNamed(schedule.getCanonicalName());
            if (annotation == null) continue;
            for (Element e : round.getElementsAnnotatedWith(annotation)) {
                if (e.getModifiers().contains(Modifier.ABSTRACT)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "nothing would run this: write the schedule on the method that "
                            + "implements this one", e);
                } else if (e.getEnclosingElement() instanceof TypeElement owner && !owner.getModifiers().contains(Modifier.ABSTRACT)
                        && !intercepted(owner)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "nothing would run this: " + owner.getSimpleName()
                            + " is not a @Component", e);
                }
            }
        }
    }

    /** What the container makes itself, and so can make a subclass of. An {@code @App}, {@code @Table} or {@code @Row} is not. */
    private static boolean intercepted(TypeElement t) {
        return t.getAnnotation(Component.class) != null || t.getAnnotation(io.github.b077as.summer.core.Module.class) != null
                || Routes.isEndpoint(t) || t.getAnnotation(io.github.b077as.summer.scheduler.Job.class) != null
                || PageCompiler.everyPage(t) != null && t.getAnnotation(Config.class) == null;
    }

    private static boolean isSummerType(TypeElement t) {
        return (t.getKind() == ElementKind.CLASS || t.getKind() == ElementKind.RECORD)
                && (t.getAnnotation(App.class) != null || t.getAnnotation(Component.class) != null || t.getAnnotation(Use.class) != null
                || t.getAnnotation(Config.class) != null || t.getAnnotation(io.github.b077as.summer.core.Module.class) != null
                || t.getAnnotation(Shared.class) != null
                || Routes.isEndpoint(t) || t.getAnnotation(io.github.b077as.summer.scheduler.Job.class) != null || PageCompiler.everyPage(t) != null)
                || t.getAnnotationMirrors().stream().anyMatch(m -> m.getAnnotationType().toString().equals(ApiSpec.PACKAGE + "DocsFor")
                || m.getAnnotationType().toString().equals(Rows.ROW)
                || m.getAnnotationType().toString().equals(Entities.TABLE)
                || m.getAnnotationType().toString().equals(PageCompiler.VIEW));
    }

    private TypeElement typeNamed(String name) {
        var all = processingEnv.getElementUtils().getAllTypeElements(name);
        return all.isEmpty() ? null : all.iterator().next();
    }

    // The Filer forbids reading and then creating the same resource, so the index is read through its path.
    private Path indexPath() throws IOException {
        // once only: the Filer refuses to create it again
        if (indexFile == null) indexFile = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", INDEX);
        return "file".equals(indexFile.toUri().getScheme()) ? Path.of(indexFile.toUri()) : null;
    }

    private FileObject indexFile;
    private List<String> index;
    private boolean looked;

    /** Read once: this compile writes a new one. */
    private List<String> known() {
        if (index == null) index = readIndex();
        return index;
    }

    private List<String> readIndex() {
        try {
            Path path = indexPath();
            return path != null && Files.isRegularFile(path) ? Files.readAllLines(path, StandardCharsets.UTF_8) : List.of();
        } catch (FilerException alreadyOpened) {
            return List.of();
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE, "summer: cannot read " + INDEX + ": " + e.getMessage());
            return List.of();
        }
    }

    private void writeIndex(Set<String> names) {
        if (indexFile == null) return;
        try (Writer w = indexFile.openWriter()) {
            for (String n : names) w.write(n + "\n");
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.NOTE, "summer: cannot write " + INDEX + ": " + e.getMessage());
        }
    }
}
