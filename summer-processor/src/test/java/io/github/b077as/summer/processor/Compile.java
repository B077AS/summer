package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Wiring;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.stream.Collectors;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Compiles sources with the processor, exactly as a build would (warnings are errors), and runs the result. */
final class Compile {
    private static final Pattern TYPE = Pattern.compile("(?m)\\b(?:class|interface|record|enum)\\s+(\\w+)");
    private static final String IMPORTS = "import io.github.b077as.summer.core.*; import io.github.b077as.summer.core.Module; "
            + "import java.util.*; import java.time.Duration; ";

    final Path out;
    final List<Diagnostic<? extends JavaFileObject>> diagnostics = new ArrayList<>();
    boolean ok;
    private final List<Path> libraries = new ArrayList<>();
    private URLClassLoader loader;
    private boolean lombok;

    /** Runs Lombok first, as annotationProcessorPaths must. */
    Compile withLombok() {
        lombok = true;
        return this;
    }

    Compile(Path out) { this.out = out; }

    Compile library(Compile lib) {
        libraries.add(lib.out);
        return this;
    }

    /** Each source is one top-level type; package and imports are added. */
    Compile sources(String pkg, String... bodies) throws IOException {
        List<JavaFileObject> files = new ArrayList<>();
        for (String body : bodies) {
            var m = TYPE.matcher(body);
            if (!m.find()) throw new IllegalArgumentException(body);
            String name = m.group(1);
            String code = "package " + pkg + "; " + IMPORTS + "\n" + body;
            if (lombok) {   // Lombok looks for lombok.config next to the file, so it has to be a real one
                files.add(onDisk(pkg, name, code));
                continue;
            }
            files.add(new SimpleJavaFileObject(URI.create("string:///" + pkg.replace('.', '/') + "/" + name + ".java"), JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignore) { return code; }
            });
        }
        Files.createDirectories(out);
        var collector = new DiagnosticCollector<JavaFileObject>();
        var compiler = ToolProvider.getSystemJavaCompiler();
        // an application that does not use security does not have the jar
        boolean secured = Arrays.stream(bodies).anyMatch(b -> b.contains("summer.security"));
        StringBuilder path = new StringBuilder(Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(p -> secured || !p.contains("summer-security")).collect(Collectors.joining(File.pathSeparator)));
        path.append(File.pathSeparator).append(out);
        for (Path lib : libraries) path.append(File.pathSeparator).append(lib);
        try (var manager = compiler.getStandardFileManager(collector, null, StandardCharsets.UTF_8)) {
            List<String> options = new ArrayList<>(List.of("-d", out.toString(), "-classpath", path.toString(), "-parameters", "-Xlint:all", "-Werror"));
            if (lombok) {
                options.set(options.indexOf("-Xlint:all"), "-Xlint:all,-processing");   // Lombok's annotations, listed by name
                options.addAll(List.of("-processorpath", System.getProperty("java.class.path"), "-processor",
                        "lombok.launch.AnnotationProcessorHider$AnnotationProcessor," + SummerProcessor.class.getName() + "," + ClaimProcessor.class.getName()));
            }
            var task = compiler.getTask(null, manager, collector, options, null, files);
            if (!lombok) task.setProcessors(List.of(new SummerProcessor(), new ClaimProcessor()));
            ok = task.call();
        }
        diagnostics.addAll(collector.getDiagnostics());
        return this;
    }

    private JavaFileObject onDisk(String pkg, String name, String code) throws IOException {
        Path root = Files.createDirectories(out.resolve("lombok-sources"));
        Files.writeString(root.resolve("lombok.config"), "config.stopBubbling = true\n"
                + "lombok.copyableAnnotations += io.github.b077as.summer.core.Config\n");
        Path file = Files.createDirectories(root.resolve(pkg)).resolve(name + ".java");
        Files.writeString(file, code);
        try (var manager = ToolProvider.getSystemJavaCompiler().getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            return manager.getJavaFileObjects(file).iterator().next();
        }
    }

    Compile expectSuccess() {
        if (!ok) throw new AssertionError("compilation failed:\n" + errors());
        return this;
    }

    String errors() {
        StringBuilder s = new StringBuilder();
        for (var d : diagnostics) if (d.getKind() != Diagnostic.Kind.NOTE) s.append(describe(d)).append('\n');
        return s.toString();
    }

    private static String describe(Diagnostic<? extends JavaFileObject> d) {
        String file = d.getSource() == null ? "?" : d.getSource().getName();
        return d.getKind() + " " + file.substring(file.lastIndexOf('/') + 1) + ":" + d.getLineNumber() + " " + d.getMessage(null);
    }

    void resource(String name, String content) throws IOException {
        Files.createDirectories(out.resolve(name).getParent());
        Files.writeString(out.resolve(name), content);
    }

    Class<?> type(String name) throws Exception {
        if (loader == null) {
            List<URL> urls = new ArrayList<>(List.of(out.toUri().toURL()));
            for (Path lib : libraries) urls.add(lib.toUri().toURL());
            loader = new URLClassLoader(urls.toArray(URL[]::new), Compile.class.getClassLoader());
        }
        return Class.forName(name, true, loader);
    }

    Summer.Builder app(String wiring) throws Exception {
        return Summer.builder((Wiring) type(wiring).getConstructor().newInstance()).environment(Map.of()).directory(out.resolve("working-directory"));
    }

    /** The value of a component that implements {@code Supplier}: how test applications report what happened. */
    @SuppressWarnings("unchecked")
    void change(Container c, String type, String to) throws Exception {
        ((java.util.function.Consumer<String>) c.get(type(type))).accept(to);
    }

    Object value(Container c, String type) throws Exception {
        return ((Supplier<?>) c.get(type(type))).get();
    }
}
