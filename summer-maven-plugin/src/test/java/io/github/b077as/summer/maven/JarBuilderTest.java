package io.github.b077as.summer.maven;

import io.github.b077as.summer.maven.JarBuilder.Library;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JarBuilderTest {
    private static final String MULTI = "Manifest-Version: 1.0\nMulti-Release: true\n";

    @TempDir Path tmp;
    private Path classes;
    private final List<String> log = new ArrayList<>(), warnings = new ArrayList<>();

    @BeforeEach void anApplication() throws IOException {
        classes = Files.createDirectories(tmp.resolve("classes"));
        file(classes, "application.properties", "a=app");
    }

    private static void file(Path root, String name, String text) throws IOException {
        Path file = root.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private Library jar(String name, String... namesAndTexts) throws IOException {
        Path file = tmp.resolve(name + ".jar");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file))) {
            for (int i = 0; i < namesAndTexts.length; i += 2) {
                out.putNextEntry(new ZipEntry(namesAndTexts[i]));
                out.write(namesAndTexts[i + 1].getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return new Library("g:" + name, file);
    }

    private JarBuilder builder(Set<String> keepFirst, Library... libraries) {
        return new JarBuilder(classes, List.of(libraries), "t.Main", Map.of(), keepFirst, log::add, warnings::add);
    }

    private JarFile merged(Library... libraries) throws IOException {
        Path target = tmp.resolve("out/app.jar");
        builder(Set.of(), libraries).merged(target);
        return new JarFile(target.toFile());
    }

    private static String text(JarFile jar, String name) throws IOException {
        ZipEntry e = jar.getEntry(name);
        return e == null ? null : new String(jar.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8);
    }

    @Test void servicesOfAllLibrariesAreJoined() throws IOException {
        file(classes, "META-INF/services/x.Y", "app.Y");
        assertEquals(List.of(), warnings);
        try (JarFile jar = merged(jar("a", "META-INF/services/x.Y", "# a comment\na.Y"), jar("b", "META-INF/services/x.Y", "b.Y # mine\na.Y\n"))) {
            assertEquals("app.Y\na.Y\nb.Y\n", text(jar, "META-INF/services/x.Y"));
        }
    }

    @Test void differentFilesOfOneNameStopTheBuildAndTheOldJarStays() throws IOException {
        Path target = tmp.resolve("out/app.jar");
        builder(Set.of()).merged(target);
        byte[] before = Files.readAllBytes(target);
        Library a = jar("a", "p/C.class", "1", "same.txt", "s"), b = jar("b", "p/C.class", "2", "same.txt", "s");
        JarBuilder.Conflict e = assertThrows(JarBuilder.Conflict.class, () -> builder(Set.of(), a, b).merged(target));
        assertTrue(e.getMessage().contains("g:a and g:b: p/C.class\n"), e.getMessage());
        assertArrayEquals(before, Files.readAllBytes(target));
        try (var files = Files.list(target.getParent())) {
            assertEquals(1, files.count(), "nothing unfinished is left");
        }
        builder(Set.of("p/C.class"), a, b).merged(target);
        try (JarFile jar = new JarFile(target.toFile())) {
            assertEquals("1", text(jar, "p/C.class"));
        }
    }

    @Test void changeFilesOfALibraryAreLeftOut() throws IOException {
        file(classes, "db/changes/0001-mine.sql", "select 1");
        try (JarFile jar = merged(jar("a", "db/changes/0002-theirs.sql", "drop table x", "db/blog/changes/1.sql", "select 2"))) {
            assertEquals("select 1", text(jar, "db/changes/0001-mine.sql"));
            assertNull(text(jar, "db/changes/0002-theirs.sql"));
            assertNull(text(jar, "db/blog/changes/1.sql"));
        }
        assertEquals(2, warnings.size(), warnings.toString());
    }

    @Test void theApplicationWinsOverALibraryAndSaysSo() throws IOException {
        try (JarFile jar = merged(jar("a", "application.properties", "a=library"))) {
            assertEquals("a=app", text(jar, "application.properties"));
        }
        assertEquals(List.of("the application's application.properties is used, not the one in g:a"), log);
    }

    @Test void classesForNewerJavaVersionsStayInUse() throws IOException {
        try (JarFile jar = merged(jar("a", "META-INF/MANIFEST.MF", MULTI, "p/C.class", "8", "META-INF/versions/21/p/C.class", "21"))) {
            assertEquals("true", jar.getManifest().getMainAttributes().getValue("Multi-Release"));
            assertEquals("21", text(jar, "META-INF/versions/21/p/C.class"));
        }
    }

    @Test void versionsJavaNeverUsedDoNotComeAlive() throws IOException {
        file(classes, "p/Mine.class", "patched");
        try (JarFile jar = merged(
                jar("plain", "q/D.class", "used", "META-INF/versions/21/q/D.class", "never used"),
                jar("multi", "META-INF/MANIFEST.MF", MULTI, "p/Mine.class", "8", "META-INF/versions/21/p/Mine.class", "21"))) {
            assertNull(text(jar, "META-INF/versions/21/q/D.class"));
            assertNull(text(jar, "META-INF/versions/21/p/Mine.class"), "the application's own class would lose on Java 21");
        }
    }

    @Test void signaturesAndModuleDescriptorsAreLeftOutAndTheSignatureIsMentioned() throws IOException {
        try (JarFile jar = merged(jar("a", "META-INF/BC.SF", "x", "META-INF/BC.RSA", "x", "META-INF/INDEX.LIST", "x", "module-info.class", "x",
                "META-INF/versions/9/module-info.class", "x", "META-INF/versions/9/OSGI-INF/MANIFEST.MF", "x", "p/C.class", "c"))) {
            assertEquals(List.of("META-INF/MANIFEST.MF", "application.properties", "p/C.class"),
                    jar.stream().filter(e -> !e.isDirectory()).map(ZipEntry::getName).toList());
        }
        assertTrue(warnings.getFirst().startsWith("g:a is signed"), warnings.toString());
    }

    @Test void everyLicenceIsKeptUnderItsLibrary() throws IOException {
        try (JarFile jar = merged(jar("a", "META-INF/LICENSE.txt", "A"), jar("b", "META-INF/LICENSE.txt", "B", "NOTICE", "n", "p/License.class", "code"))) {
            assertEquals("A", text(jar, "META-INF/licenses/g/a/LICENSE.txt"));
            assertEquals("B", text(jar, "META-INF/licenses/g/b/LICENSE.txt"));
            assertEquals("n", text(jar, "META-INF/licenses/g/b/NOTICE"));
            assertEquals("code", text(jar, "p/License.class"));
        }
    }

    @Test void nativeCodeIsAllowedOnlyWhereThereIsSome() throws IOException {
        try (JarFile jar = merged(jar("a", "org/x/linux/libx.so", "elf"))) {
            assertEquals("ALL-UNNAMED", jar.getManifest().getMainAttributes().getValue("Enable-Native-Access"));
        }
        try (JarFile jar = merged(jar("b", "p/C.class", "c"))) {
            assertNull(jar.getManifest().getMainAttributes().getValue("Enable-Native-Access"));
        }
    }

    @Test void theSameInputGivesTheSameBytes() throws IOException {
        Library a = jar("a", "p/C.class", "c", "META-INF/services/x.Y", "a.Y");
        Path one = tmp.resolve("1.jar"), two = tmp.resolve("2.jar");
        builder(Set.of(), a).merged(one);
        file(classes, "application.properties", "a=app");    // only the time differs
        builder(Set.of(), a).merged(two);
        assertArrayEquals(Files.readAllBytes(one), Files.readAllBytes(two));
    }

    /** Really started: a service found through a merged file, and a folder of a library. */
    @Test void bothKindsStart() throws Exception {
        Path source = tmp.resolve("source"), library = Files.createDirectories(tmp.resolve("library"));
        file(source, "t/Main.java", """
                package t;
                public class Main { void main(String[] args) {
                    for (var s : java.util.ServiceLoader.load(Runnable.class)) s.run();
                    System.out.println(Main.class.getResource("/data/") != null); } }""");
        file(source, "l/Lib.java", "package l; public class Lib implements Runnable { public void run() { System.out.println(\"library\"); } }");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-d", classes.toString(), source.resolve("t/Main.java").toString()));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-d", library.toString(), source.resolve("l/Lib.java").toString()));
        Path file = tmp.resolve("lib one+1.jar");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(file))) {
            for (String folder : List.of("data/")) {
                out.putNextEntry(new ZipEntry(folder));
                out.closeEntry();
            }
            for (Map.Entry<String, byte[]> e : Map.of("l/Lib.class", Files.readAllBytes(library.resolve("l/Lib.class")),
                    "data/x", new byte[1], "META-INF/services/java.lang.Runnable", "l.Lib".getBytes(StandardCharsets.UTF_8)).entrySet()) {
                out.putNextEntry(new ZipEntry(e.getKey()));
                out.write(e.getValue());
                out.closeEntry();
            }
        }
        Library lib = new Library("g:lib", file);
        builder(Set.of(), lib).merged(tmp.resolve("one.jar"));
        assertEquals(List.of("library", "true"), start(tmp.resolve("one.jar")));

        Path folder = tmp.resolve("app");
        file(folder, "lib/of-an-older-build.jar", "");
        file(folder, "lib/notes.txt", "not ours");
        builder(Set.of(), lib).withLibFolder(folder, "app");
        assertEquals(List.of("library", "true"), start(folder.resolve("app.jar")));
        assertFalse(Files.exists(folder.resolve("lib/of-an-older-build.jar")));
        assertTrue(Files.exists(folder.resolve("lib/notes.txt")));
        assertArrayEquals(Files.readAllBytes(file), Files.readAllBytes(folder.resolve("lib/lib one+1.jar")));
    }

    private static List<String> start(Path jar) throws Exception {
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", jar.toString())
                .redirectErrorStream(true).start();
        List<String> lines = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        p.waitFor();
        return lines;
    }
}
