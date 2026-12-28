package io.github.b077as.summer.docs;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The documentation is right: its examples compile, its links lead somewhere, and every page says what it is. */
class PagesTest {
    private static final Pattern CODE = Pattern.compile("(?ms)^(`{3,})(\\w*)[ \\t]*([^\\n]*)\\n(.*?)^\\1[ \\t]*$");
    private static final Pattern HEADING = Pattern.compile("(?m)^#{1,6} +(.+?) *$");
    private static final Pattern LINK = Pattern.compile("\\[[^\\]]*]\\(([^)\\s]+)\\)");
    private static final Pattern IMPORT = Pattern.compile("(?m)^import [^\\n]+\\n");
    private static final String IMPORTS = Stream.of("core", "web", "stomp", "http", "data", "redis", "security", "scheduler", "pages", "mail", "client", "openapi", "starter", "test")
            .map(p -> "import io.github.b077as.summer." + p + ".*;").reduce("", String::concat)
            + "import java.util.*;import java.io.*;import java.math.*;import java.nio.file.*;import java.time.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;import lombok.*;import lombok.extern.slf4j.*;"
            + "import org.junit.jupiter.api.Test;import static org.junit.jupiter.api.Assertions.*;"
            // names that two of the packages above have
            + "import io.github.b077as.summer.core.Module;";

    private record Page(Path file, Map<String, String> head, String text) {
        String name() { return file.getFileName().toString(); }

        String withoutCode() { return CODE.matcher(text).replaceAll(""); }
    }

    private static List<Page> pages() throws IOException {
        List<Page> out = new ArrayList<>();
        try (var files = Files.walk(Path.of("pages"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".md")).sorted().toList()) {
                String text = Files.readString(file).replace("\r\n", "\n");
                int end = text.indexOf("\n---\n", 3);
                assertTrue(text.startsWith("---\n") && end > 0, file + " does not start with its title between two lines of ---");
                Map<String, String> head = new HashMap<>();
                for (String line : text.substring(4, end).split("\n")) {
                    String[] parts = line.split(":", 2);
                    assertEquals(2, parts.length, file + ": " + line);
                    head.put(parts[0].strip(), parts[1].strip());
                }
                out.add(new Page(file, head, text.substring(end + 5)));
            }
        }
        assertFalse(out.isEmpty());
        return out;
    }

    @Test
    void everyPageSaysWhatItIs() throws IOException {
        Map<String, Path> names = new TreeMap<>();
        Map<String, Path> positions = new TreeMap<>();
        for (Page page : pages()) {
            assertEquals(Set.of("title", "group", "position", "description"), page.head().keySet(), page.file().toString());
            assertTrue(page.name().matches("[a-z0-9-]+\\.md"), page.name());
            int length = page.head().get("description").length();
            assertTrue(length >= 50 && length <= 170, page.file() + ": search engines show 50 to 170 characters of a description, not " + length);
            Path twin = names.put(page.name(), page.file());
            assertTrue(twin == null, twin + " and " + page.file() + " would have one address");
            twin = positions.put(page.head().get("position"), page.file());
            assertTrue(twin == null, twin + " and " + page.file() + " have the same position");
            assertFalse(page.withoutCode().lines().anyMatch(l -> l.startsWith("# ")), page.file() + ": the title comes from the top of the file");
        }
    }

    @Test
    void everyLinkLeadsSomewhere() throws IOException {
        Map<Path, Set<String>> headings = new HashMap<>();
        for (Page page : pages()) {
            Set<String> ids = new HashSet<>();
            HEADING.matcher(page.withoutCode()).results().forEach(m -> {
                String id = m.group(1).replace("`", "").toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N} _-]", "").replace(' ', '-');
                String unique = id;
                for (int i = 1; !ids.add(unique); i++) unique = id + "-" + i;
            });
            headings.put(page.file().normalize(), ids);
        }
        for (Page page : pages()) {
            LINK.matcher(page.withoutCode()).results().map(m -> m.group(1)).filter(l -> !l.startsWith("https://")).forEach(link -> {
                String[] parts = link.split("#", 2);
                Path to = parts[0].isEmpty() ? page.file().normalize() : page.file().resolveSibling(parts[0]).normalize();
                assertTrue(headings.containsKey(to), page.file() + " links to " + link + ", which is not a page");
                assertTrue(parts.length == 1 || headings.get(to).contains(parts[1]), page.file() + " links to " + link + ": no such heading");
            });
        }
    }

    @TestFactory
    Stream<DynamicTest> theExamplesCompile(@TempDir Path folder) throws IOException {
        return pages().stream().map(page -> DynamicTest.dynamicTest(page.name(), () -> compile(page, folder.resolve(page.name()))));
    }

    private static void compile(Page page, Path folder) throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        int round = 0;
        for (var m : CODE.matcher(page.text()).results().toList()) {
            String name = m.group(3).strip();
            // a template or the texts of a page: the build reads them together with the classes
            boolean resource = name.startsWith("templates/") || name.matches("messages\\w*\\.properties");
            if (!resource && (!m.group(2).equals("java") || name.isEmpty())) continue;
            assertTrue(resource || name.matches("\\w+\\.java"), page.file() + ": " + name);
            // the file comes again: what stood there until now has to be right too
            if (files.containsKey(name)) compile(page, files, folder.resolve(String.valueOf(round++)));
            files.put(name, m.group(4));
        }
        if (!files.isEmpty()) compile(page, files, folder.resolve(String.valueOf(round)));
    }

    private static void compile(Page page, Map<String, String> files, Path folder) throws IOException {
        Path sources = Files.createDirectories(folder.resolve("src/example"));
        Files.writeString(folder.resolve("src/lombok.config"), "config.stopBubbling = true\nlombok.copyableAnnotations += io.github.b077as.summer.core.Config\nlombok.copyableAnnotations += io.github.b077as.summer.core.Default\n");
        // an application that does not use security does not have the jar
        boolean unsecured = files.values().stream().anyMatch(f -> f.contains("@App\n") || f.contains(".App\n"))
                && files.values().stream().noneMatch(f -> f.contains("Security.class"));
        String imports = unsecured ? IMPORTS.replace("import io.github.b077as.summer.security.*;", "") : IMPORTS;
        List<Path> written = new ArrayList<>();
        Path out = Files.createDirectories(folder.resolve("out"));
        for (var file : files.entrySet()) {
            if (!file.getKey().endsWith(".java")) {
                Path resource = out.resolve(file.getKey());
                Files.createDirectories(resource.getParent());
                Files.writeString(resource, file.getValue());
                continue;
            }
            StringBuilder own = new StringBuilder();
            IMPORT.matcher(file.getValue()).results().forEach(m -> own.append(m.group().strip()));
            String body = IMPORT.matcher(file.getValue()).replaceAll("\n");
            written.add(Files.writeString(sources.resolve(file.getKey()), "package example;" + imports + own + body));
        }
        String libraries = Stream.of(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(jar -> !unsecured || !jar.contains("summer-security")).collect(Collectors.joining(File.pathSeparator));
        var problems = new DiagnosticCollector<JavaFileObject>();
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var manager = compiler.getStandardFileManager(problems, null, StandardCharsets.UTF_8)) {
            List<String> options = List.of("-d", out.toString(), "-classpath", libraries, "-processorpath", libraries,
                    "-parameters", "-Xlint:all,-processing", "-Werror", "-processor", "lombok.launch.AnnotationProcessorHider$AnnotationProcessor,"
                            + "io.github.b077as.summer.processor.SummerProcessor,io.github.b077as.summer.processor.ClaimProcessor");
            boolean ok = compiler.getTask(null, manager, problems, options, null, manager.getJavaFileObjectsFromPaths(written)).call();
            StringBuilder said = new StringBuilder(page.file() + " has an example that does not compile:\n");
            for (var d : problems.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.NOTE) continue;
                String name = d.getSource() == null ? "" : Path.of(d.getSource().getName()).getFileName().toString();
                said.append(name).append(':').append(d.getLineNumber()).append(' ').append(d.getMessage(Locale.ROOT)).append('\n');
            }
            assertTrue(ok, said.toString());
        }
        run(page, files.keySet(), out);
    }

    /** The tests a page shows have to pass as well. */
    private static void run(Page page, Set<String> files, Path out) throws IOException {
        List<String> tests = files.stream().filter(f -> f.endsWith("Test.java")).map(f -> "example." + f.replace(".java", "")).toList();
        if (tests.isEmpty()) return;
        // for the pages whose application has a database
        Files.writeString(out.resolve("application.properties"), "db.url=jdbc:h2:mem:pages\ndb.schema=apply\n");
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[] {out.toUri().toURL()}, before)) {
            thread.setContextClassLoader(loader);
            var request = LauncherDiscoveryRequestBuilder.request();
            for (String test : tests) request.selectors(DiscoverySelectors.selectClass(loader, test));
            var summary = new SummaryGeneratingListener();
            LauncherFactory.create().execute(request.build(), summary);
            StringBuilder said = new StringBuilder(page.file() + " shows a test that fails:\n");
            summary.getSummary().getFailures().forEach(f -> said.append(f.getTestIdentifier().getDisplayName()).append(": ").append(f.getException()).append('\n'));
            assertEquals(0, summary.getSummary().getTotalFailureCount(), said.toString());
            assertTrue(summary.getSummary().getTestsSucceededCount() >= tests.size(), page.file() + ": its tests did not run");
        } finally {
            thread.setContextClassLoader(before);
        }
    }
}
