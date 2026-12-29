package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Wiring mistakes fail the build, on the file and line that caused them. Also libraries and partial compiles. */
class BuildErrorsTest {
    @TempDir Path dir;

    /** Expects a failed build whose errors include {@code message} reported in {@code file}. */
    private void fails(String file, String message, String... sources) throws IOException {
        List<String> all = new ArrayList<>(List.of("@App public class Main { }"));
        all.addAll(List.of(sources));
        Compile c = new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all.toArray(String[]::new));
        assertFalse(c.ok, "expected a failed build");
        Pattern expected = Pattern.compile("ERROR " + Pattern.quote(file) + ".java:2 .*" + Pattern.quote(message));
        assertTrue(expected.matcher(c.errors()).find(), () -> "expected '" + message + "' in " + file + ":\n" + c.errors());
    }

    @Test void cycle() throws IOException {
        fails("A", "dependency cycle: A -> B -> A", "@Component public class A { public A(B b) { } }",
                "@Component public class B { public B(A a) { } }");
    }

    /** Without an error the changes of a failed method would stay, and nobody would know until then. */
    @Test void aTransactionNobodyStarts() throws IOException {
        String tx = "@io.github.b077as.summer.data.Tx ";
        String nothing = "nothing would start a transaction here";
        fails("A", nothing, "public interface A { " + tx + "void move(); }", "@Component public class B implements A { public void move() { } }");
        fails("A", nothing, "public abstract class A { " + tx + "public abstract void move(); }",
                "@Component public class B extends A { public void move() { } }");
        fails("A", nothing, "@io.github.b077as.summer.data.Row public record A(long id) { " + tx + "public void move() { } }");
        fails("A", nothing, "@io.github.b077as.summer.data.Table public class A { @io.github.b077as.summer.data.Id public Long id; " + tx + "public void move() { } }");
        fails("A", nothing, "public class A { " + tx + "public void move() { } }");
        Compile app = new Compile(dir.resolve("app")).sources("t", "@App public class Main { " + tx + "public void move() { } }");
        assertFalse(app.ok);
        assertTrue(app.errors().contains(nothing), app.errors());
        new Compile(dir.resolve("fine")).sources("t", "@App public class Main { }", "public interface A { " + tx + "default void move() { } }",
                "@Component public class B implements A { }").expectSuccess();
    }

    @Test void missingBean() throws IOException {
        fails("A", "no component of type Runnable. Is it missing @Component", "@Component public class A { public A(Runnable r) { } }");
        fails("A", "@Config(\"the.key\")", "@Component public class A { public A(String url) { } }");
    }

    @Test void ambiguousBean() throws IOException {
        fails("U", "2 components of type Svc (s1, s2); name the parameter after one of them", "public interface Svc { }",
                "@Component public class S1 implements Svc { }", "@Component public class S2 implements Svc { }",
                "@Component public class U { public U(Svc svc) { } }");
    }

    @Test void aConstructorCannotReceiveItself() throws IOException {
        fails("A", "take Provider<A>", "@Component public class A { public A(A self) { } }");
    }

    @Test void genericsAreRespected() throws IOException {
        fails("U", "no component of type Repo<String>", "public interface Repo<T> { }",
                "@Component public class Numbers implements Repo<Integer> { }",
                "@Component public class U { public U(Repo<String> repo) { } }");
    }

    @Test void badConfigType() throws IOException {
        fails("C", "configuration cannot produce a Thread", "@Config(\"x\") public record C(Thread worker) { }",
                "@Component public class A { public A(C c) { } }");
        fails("C", "contains itself", "@Config(\"x\") public record C(Optional<C> inner) { }");
    }

    @Test void scopesAndConditionsCannotLeak() throws IOException {
        fails("A", "is @PerRequest: take Provider<R>", "@Component public class A { public A(R r) { } }",
                "@Component @PerRequest public class R { }");
        fails("A", "only exists under a startup condition", "@Component public class A { public A(R r) { } }",
                "@Component @When(property = \"on\") public class R { }");
    }

    @Test void membersTheWiringCannotCall() throws IOException {
        fails("A", "no constructor", "@Component public class A { private A() { } }");
        fails("A", "2 constructors", "@Component public class A { public A() { } public A(Main m) { } }");
        fails("A", "lifecycle method", "@Component public class A { @PostInit private void go() { } }");
        fails("A", "@On takes exactly one parameter", "@Component public class A { @On void on() { } }");
        fails("A", "take no parameters", "@Component public class A { @PreDispose void stop(int code) { } }");
        fails("A", "static", "@Component public class A { static class Inner { } @Component class B { } }");
    }

    @Test void misuseOfTheAnnotations() throws IOException {
        fails("M", "@Provide methods belong in a @Module", "@Component public class M { @Provide public String s() { return \"\"; } }");
        fails("Main2", "only one @App", "@App public class Main2 { }");
        fails("M", "choose one of each, lazy", "@Module public class M { @Provide(each = true, lazy = true) public String s() { return \"\"; } }");
    }

    /** Such a method would never be called, and nobody would know until it is missed. */
    @Test void aMethodNobodyCalls() throws IOException {
        String web = "io.github.b077as.summer.web.";
        String jobs = "io.github.b077as.summer.scheduler.";
        String component = "@Component public class B extends A { }";
        fails("A", "@Get makes a route in a @Controller", "public class A { @" + web + "Get(\"/x\") public String x() { return \"\"; } }");
        fails("A", "@Get makes a route in a @Controller", "public abstract class A { @" + web + "Get(\"/x\") public String x() { return \"\"; } }",
                "@" + web + "Controller public class B extends A { @" + web + "Get(\"/y\") public String y() { return \"\"; } }");
        fails("A", "@Catch methods belong in", "public abstract class A { @" + web + "Catch public " + web
                + "NotFound x(IllegalStateException e) { return null; } }", component);
        fails("A", "@Provide methods belong in a @Module", "public abstract class A { @Provide public Runnable x() { return null; } }",
                "@Module public class B extends A { @PostInit void go() { } }");
        fails("A", "nothing would run this", "public abstract class A { @" + jobs + "Every(\"1m\") public abstract void tick(); }",
                "@Component public class B extends A { public void tick() { } }");
        for (String[] one : new String[][] {{"@PostInit void go() { }", "@PostInit is for a component"}, {"@On void on(String s) { }", "@On is for a component"},
                {"@Provide Runnable x() { return null; }", "@Provide methods belong in a @Module"},
                {"@" + web + "Get(\"/x\") String x() { return \"\"; }", "@Get makes a route"},
                {"@" + jobs + "Every(\"1m\") void tick() { }", "nothing would run this"}}) {
            Compile app = new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", "@App public class Main { " + one[0] + " }");
            assertFalse(app.ok, one[0]);
            assertTrue(app.errors().contains(one[1]), app.errors());
        }
    }

    /** On the line of the application, not in the generated code. */
    @Test void whatTheGeneratedCodeCannotDoIsSaidWhereItIsWritten() throws IOException {
        fails("A", "cannot throw Throwable", "@Component public class A { public A() throws Throwable { } }");
        fails("A", "cannot throw Throwable", "@Component public class A { @PostInit void go() throws Throwable { } }");
        fails("A", "cannot throw Throwable", "@io.github.b077as.summer.web.Controller public class A {"
                + " @io.github.b077as.summer.web.Get public String x() throws Throwable { return \"\"; } }");
        fails("A", "a @Module is a singleton", "@Module @PerRequest public class A { @Provide Runnable r() { return null; } }");
        fails("A", "bound from properties", "@Module public class A { @Provide C c() { return new C(9); } }",
                "@Config(\"c\") public record C(@Default(\"1\") int size) { }");
        fails("C", "it would do nothing", "@Config(\"c\") public record C(@Default(\"1\") Optional<Integer> size) { }");
        fails("A", "do nothing on a parameter of a route", "@io.github.b077as.summer.web.Controller public class A {"
                + " @io.github.b077as.summer.web.Get public String x(@Config(\"admin.key\") String key) { return key; } }");
    }

    @Test void aClassInAnotherPackageMustBePublic() throws IOException {
        Compile lib = new Compile(dir.resolve("lib")).sources("lib",
                "@Module public class Hidden { @Provide Runnable task() { return () -> { }; } }").expectSuccess();
        Compile app = new Compile(dir.resolve("app")).library(lib).sources("t", "@App @Use(lib.Hidden.class) public class Main { }");
        assertFalse(app.ok);
        assertTrue(app.errors().contains("make it public"), app.errors());
    }

    @Test void librariesContributeBeansOnlyWhenImported() throws Exception {
        Compile lib = new Compile(dir.resolve("lib")).sources("lib",
                "public class Client { public final String url; public Client(String url) { this.url = url; } }",
                "@Config(\"client\") public record ClientConfig(@Default(\"http://localhost\") String url) { }",
                "@Module public class ClientModule { @Provide public Client github(ClientConfig c) { return new Client(c.url()); } }")
                .expectSuccess();
        String use = "@Component public class U implements java.util.function.Supplier<String> { private final String s;"
                + " public U(lib.Client github) { s = github.url; } public String get() { return s; } }";

        Compile without = new Compile(dir.resolve("without")).library(lib).sources("t", "@App public class Main { }", use);
        assertFalse(without.ok);
        assertTrue(without.errors().contains("library that needs @Use"), without.errors());

        Compile with = new Compile(dir.resolve("with")).library(lib)
                .sources("t", "@App @Use(lib.ClientModule.class) public class Main { }", use).expectSuccess();
        try (Container app = with.app("t.MainWiring").property("client.url", "https://api").start()) {
            assertEquals("https://api", with.value(app, "t.U"));
        }
    }

    /** The recommended way: a class of its own holds the list. */
    @Test void aClassOfItsOwnHoldsTheList() throws Exception {
        Path out = dir.resolve("modules");
        Compile lib = new Compile(dir.resolve("lib")).sources("lib", "@Component public class One { }", "@Component public class Two { }").expectSuccess();
        for (String app : List.of("@App @Use(Modules.class) public class Main { }", "@App public class Main { }")) {
            Path to = out.resolve(app.contains("Use") ? "named" : "alone");
            Compile first = new Compile(to).library(lib).sources("t", app, "@Use(lib.One.class) public class Modules { }").expectSuccess();
            try (Container c = first.app("t.MainWiring").start()) {
                assertEquals(1, c.componentCount());
            }
            // only the list changes, as an IDE would compile it
            Files.delete(to.resolve("t/MainWiring.class"));
            Files.delete(to.resolve("t/MainWiring.java"));
            Compile second = new Compile(to).library(lib).sources("t", "@Use({lib.One.class, lib.Two.class}) public class Modules { }").expectSuccess();
            try (Container c = second.app("t.MainWiring").start()) {
                assertEquals(2, c.componentCount());
            }
        }
    }

    @Test void compilingOnlyTheChangedFilesStillWiresEverything() throws Exception {
        Path out = dir.resolve("incremental");
        String main = "@App public class Main { }";
        new Compile(out).sources("t", main, "@Component public class A { }", "@Component public class B { public B(A a) { } }").expectSuccess();

        // a new component alone, as an IDE would compile it: the stale generated class is removed first
        Files.delete(out.resolve("t/MainWiring.class"));
        Files.delete(out.resolve("t/MainWiring.java"));
        Compile second = new Compile(out).sources("t", "@Component public class C { public C(B b) { } }").expectSuccess();
        try (Container app = second.app("t.MainWiring").start()) {
            assertEquals(3, app.componentCount());
        }
        // a component loses its annotation
        Files.delete(out.resolve("t/MainWiring.class"));
        Files.delete(out.resolve("t/MainWiring.java"));
        Compile third = new Compile(out).sources("t", "public class C { }").expectSuccess();
        try (Container app = third.app("t.MainWiring").start()) {
            assertEquals(2, app.componentCount());
        }
        assertEquals(List.of("t.A", "t.B", "t.Main"), Files.readAllLines(out.resolve("META-INF/summer/index")));
    }

    /** The wiring holds the checks of the records it reads, so it is out of date when only such a record changes. */
    @Test void compilingOnlyARecordStillChecksItsNewConstraint() throws Exception {
        String web = "import io.github.b077as.summer.web.*; ";
        Path out = dir.resolve("incremental");
        new Compile(out).sources("t", "@App public class Main { }", web + "public record Name(String text) { }", web + "public record User(Name name) { }",
                web + "@Controller public class Api { @Post(\"/users\") String add(User user) { return \"ok\"; } }",
                web + "public class Outer { @Controller public static class Inner { @Get(\"/inner\") public String x() { return \"\"; } } }").expectSuccess();
        for (String[] step : new String[][] {{"public record Name(@Length(max = 3) String text) { }", "400", "200"},
                {"public class Outer { public static class Inner { public String x() { return \"\"; } } }", "400", "404"}}) {
            Files.delete(out.resolve("t/MainWiring.class"));
            Files.delete(out.resolve("t/MainWiring.java"));
            Compile next = new Compile(out).sources("t", web + step[0]).expectSuccess();
            try (Container app = next.app("t.MainWiring").start()) {
                Handler h = app.get(Handler.class);
                assertEquals(step[1], String.valueOf(InProcess.post("/users").header("Content-Type", "application/json")
                        .body("{\"name\":{\"text\":\"abcd\"}}").send(h).status()));
                assertEquals(step[2], String.valueOf(InProcess.get("/inner").send(h).status()));
            }
        }
    }

    @Test void theGeneratedCodeHasNoReflection() throws Exception {
        Compile c = new Compile(dir.resolve("plain")).sources("t", "@App public class Main { }",
                "@Component public class A implements Runnable { public void run() { } }").expectSuccess();
        String bytes = new String(Files.readAllBytes(c.out.resolve("t/MainWiring.class")), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertFalse(bytes.contains("java/lang/reflect"));
        assertFalse(bytes.contains("forName"));
    }
}
