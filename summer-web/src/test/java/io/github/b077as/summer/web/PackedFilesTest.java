package io.github.b077as.summer.web;

import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.http.Method;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Static files of the application itself, once from a jar and once from the directory they are in before it is packed. */
class PackedFilesTest {
    @TempDir Path dir;

    private final Map<String, byte[]> files = new LinkedHashMap<>();

    private void file(String name, String content) { files.put(name, content.getBytes(StandardCharsets.UTF_8)); }

    /** The same files as a jar, folders listed as every packager does, and as a directory. */
    private List<Path> packed(String name) throws IOException {
        Path jar = dir.resolve(name + ".jar");
        Path classes = Files.createDirectories(dir.resolve(name));
        Set<String> folders = new HashSet<>();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (var f : files.entrySet()) {
                for (int slash = f.getKey().indexOf('/'); slash > 0; slash = f.getKey().indexOf('/', slash + 1)) {
                    String folder = f.getKey().substring(0, slash + 1);
                    if (folders.add(folder)) add(out, folder, new byte[0]);
                }
                add(out, f.getKey(), f.getValue());
                Path file = classes.resolve(f.getKey());
                Files.createDirectories(file.getParent());
                Files.write(file, f.getValue());
            }
        }
        return List.of(jar, classes);
    }

    private static void add(JarOutputStream out, String name, byte[] content) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(0);   // a build that can be repeated gives every file the same time
        out.putNextEntry(entry);
        out.write(content);
        out.closeEntry();
    }

    private interface Check {
        void on(Router router) throws Exception;
    }

    private static Router router(ClassLoader application, String... web) {
        Map<String, String> settings = new LinkedHashMap<>();
        for (int i = 0; i < web.length; i += 2) settings.put(web[i], web[i + 1]);
        Router router = new Router(Optional.empty(), Optional.empty(), List.of(), List.of(), Optional.empty(), Map.of(), settings);
        router.files(application, "app.Main", List.of("blog"));
        return router;
    }

    private static void with(List<Path> places, Check check, String... web) throws Exception {
        for (Path place : places) {
            try (URLClassLoader application = new URLClassLoader(new URL[] {place.toUri().toURL()}, null)) {
                check.on(router(application, web));
            }
        }
    }

    @Test void filesOfTheApplicationAreServedLikeThoseOnDisk() throws Exception {
        file("static/index.html", "<p>home</p>");
        file("static/css/site.css", "0123456789");
        file("static/css/empty.css", "");
        file("static/img/a b.svg", "<svg/>");
        with(packed("app"), h -> {
            var home = InProcess.get("/").send(h);
            assertEquals("<p>home</p>", home.text());
            assertEquals("text/html; charset=utf-8", home.header("Content-Type"));
            assertEquals("<svg/>", InProcess.get("/img/a%20b.svg").send(h).text());
            assertEquals(200, InProcess.get("/css/empty.css").send(h).status());
            for (int time = 0; time < 2; time++) {   // read from the jar, then from memory
                var css = InProcess.get("/css/site.css").send(h);
                assertEquals("0123456789", css.text());
                assertEquals("text/css; charset=utf-8", css.header("Content-Type"));
                assertEquals("no-cache", css.header("Cache-Control"));
                assertEquals("nosniff", css.header("X-Content-Type-Options"));
                assertEquals(304, InProcess.get("/css/site.css").header("If-None-Match", css.header("ETag")).send(h).status());
                var part = InProcess.get("/css/site.css").header("Range", "bytes=2-4").send(h);
                assertEquals(206, part.status());
                assertEquals("234", part.text());
                assertEquals("bytes 2-4/10", part.header("Content-Range"));
                assertEquals("789", InProcess.get("/css/site.css").header("Range", "bytes=-3").send(h).text());
                assertEquals(416, InProcess.get("/css/site.css").header("Range", "bytes=10-").send(h).status());
            }
        }, "static.dir", "classpath:static");
    }

    @Test void theStaticFolderIsServedWithoutBeingAskedFor() throws Exception {
        file("app/Main.class", "");
        file("static/a.txt", "a");
        file("static/blog", "a file is not a folder");
        List<Path> places = packed("app");
        with(places, h -> {
            assertEquals("a", InProcess.get("/a.txt").send(h).text());
            assertEquals(200, InProcess.get("/blog").send(h).status());
        });
        with(places, h -> assertEquals(404, InProcess.get("/a.txt").send(h).status()), "static.dir", "");
        files.remove("static/blog");
        file("static/blog/b.txt", "b");
        with(packed("sites"), h -> {
            for (String path : List.of("/blog/b.txt", "/BLOG/b.txt", "/Blog/B.TXT")) assertEquals(404, InProcess.get(path).send(h).status(), path);
        });
        files.keySet().removeIf(name -> name.startsWith("static"));
        with(packed("none"), h -> assertEquals(404, InProcess.get("/a.txt").send(h).status()));
    }

    @Test void nothingButTheFolderIsReachable() throws Exception {
        file("application.properties", "SECRET");
        file("templates/page.html", "SECRET");
        file("app/Main.class", "SECRET");
        file("static-old/x.txt", "SECRET");
        file("static/.env", "SECRET");
        file("static/.git/config", "SECRET");
        file("static/other/secret.txt", "SECRET");
        file("static/site/index.html", "home");
        file("static/site/sub/data.txt", "data");
        with(packed("app"), h -> {
            assertEquals("home", InProcess.get("/").send(h).text());
            assertEquals("data", InProcess.get("/sub/data.txt").send(h).text());
            for (String target : new String[] {"/../application.properties", "/..%2F..%2Fapplication.properties", "/..%5C..%5Capplication.properties",
                    "/%2e%2e/other/secret.txt", "/sub/..%2F..%2Fother%2Fsecret.txt", "/sub", "/sub/", "/sub//data.txt", "/sub/data.txt/", "/sub%2Fdata.txt",
                    "/sub/data.txt%00.html", "/sub/data.txt.", "/sub/data.txt%20", "/sub/data.txt::$DATA", "/application.properties", "/templates/page.html",
                    "/app/Main.class", "/!/application.properties", "/sub/data.txt!/application.properties"}) {
                var r = InProcess.get(target).send(h);
                assertTrue(r.status() == 404 || r.status() == 400, target + " gave " + r.status());
                assertFalse(r.text().contains("SECRET"), target);
            }
            String[] pieces = {"/", "..", ".", "%2e", "%2f", "%5c", "%00", "application.properties", "templates", "page.html", "other", "secret.txt",
                    "static", "sub", "data.txt", "\\", ":", "!", "%25", "%23", "%3f", " "};
            Random random = new Random(3);
            for (int round = 0; round < 20_000; round++) {
                StringBuilder target = new StringBuilder("/");
                for (int i = random.nextInt(8); i >= 0; i--) target.append(pieces[random.nextInt(pieces.length)]);
                var r = InProcess.get(target.toString()).send(h);
                assertTrue(r.status() == 200 || r.status() == 404 || r.status() == 400, target + " gave " + r.status());
                assertFalse(r.text().contains("SECRET"), target.toString());
            }
        }, "static.dir", "classpath:static/site");
        with(packed("app"), h -> {
            for (String target : new String[] {"/.env", "/%2eenv", "/.git/config", "/%2egit/config"}) {
                assertEquals(404, InProcess.get(target).send(h).status(), target);
            }
        }, "static.dir", "classpath:/static/");
    }

    /** Files that are not kept in memory: too large, or too many. */
    @Test void largeFilesAreReadFromTheJar() throws Exception {
        byte[] large = new byte[(1 << 20) + 5];
        new Random(4).nextBytes(large);
        files.put("static/large.bin", large);
        for (int i = 0; i < 40; i++) files.put("static/" + i + ".bin", Arrays.copyOf(new byte[] {(byte) i}, 1 << 20));
        with(packed("app"), h -> {
            for (int time = 0; time < 2; time++) {
                assertArrayEquals(large, InProcess.get("/large.bin").send(h).body());
                var end = InProcess.get("/large.bin").header("Range", "bytes=" + (large.length - 20_000) + "-").send(h);
                assertEquals(206, end.status());
                assertArrayEquals(Arrays.copyOfRange(large, large.length - 20_000, large.length), end.body());
                for (int i = 0; i < 40; i++) {
                    byte[] body = InProcess.get("/" + i + ".bin").send(h).body();
                    assertEquals(1 << 20, body.length);
                    assertEquals(i, body[0]);
                }
            }
        }, "static.dir", "classpath:static");
    }

    /** With the size and the time of the file, as on disk, a browser would keep the old one. */
    @Test void anotherContentHasAnotherTag() throws Exception {
        String[] tags = new String[2];
        for (int i = 0; i < 2; i++) {
            file("static/a.css", "color: " + (i == 0 ? "red" : "tan"));
            int now = i;
            with(packed("app" + i).subList(0, 1), h -> tags[now] = InProcess.get("/a.css").send(h).header("ETag"), "static.dir", "classpath:static");
        }
        assertNotEquals(tags[0], tags[1]);
    }

    @Test void aSmallTextFileIsCompressedWhenThatIsOn() throws Exception {
        file("static/a.css", "a { } ".repeat(1000));
        with(packed("app").subList(0, 1), h -> {
            var small = InProcess.get("/a.css").header("Accept-Encoding", "gzip").send(h);
            assertEquals("gzip", small.header("Content-Encoding"));
            assertTrue(small.body().length < 1000);
            assertEquals("a { } ".repeat(1000), InProcess.get("/a.css").send(h).text());
        }, "static.dir", "classpath:static", "compression.enabled", "true");
    }

    @Test void onlyTheStaticFolderCanBeNamedAndItMustExist() throws Exception {
        file("static/a.txt", "a");
        file("templates/page.html", "SECRET");
        List<Path> places = packed("app");
        for (String wrong : new String[] {"classpath:", "classpath:/", "classpath:templates", "classpath:static/../templates", "classpath:static/..",
                "classpath:static//", "classpath:static-old", "classpath:static/.git", "classpath:static\\..", "classpath:Static"}) {
            var e = assertThrows(IllegalStateException.class, () -> with(places, h -> { }, "static.dir", wrong), wrong);
            assertTrue(e.getMessage().contains("src/main/resources/static"), e.getMessage());
        }
        for (Path place : places) {
            var e = assertThrows(IllegalStateException.class, () -> with(List.of(place), h -> { }, "static.dir", "classpath:static/blog"));
            assertTrue(e.getMessage().contains("the application has no folder static/blog"), e.getMessage());
        }
    }
}
