package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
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
        fails("A", "lifecycle method", "@Component public class A { @Start private void go() { } }");
        fails("A", "@On takes exactly one parameter", "@Component public class A { @On void on() { } }");
        fails("A", "take no parameters", "@Component public class A { @Stop void stop(int code) { } }");
        fails("A", "static", "@Component public class A { static class Inner { } @Component class B { } }");
    }

    @Test void misuseOfTheAnnotations() throws IOException {
        fails("M", "@Provide methods belong in a @Module", "@Component public class M { @Provide public String s() { return \"\"; } }");
        fails("Main2", "only one @App", "@App public class Main2 { }");
        fails("M", "choose one of each, lazy", "@Module public class M { @Provide(each = true, lazy = true) public String s() { return \"\"; } }");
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

    @Test void theGeneratedCodeHasNoReflection() throws Exception {
        Compile c = new Compile(dir.resolve("plain")).sources("t", "@App public class Main { }",
                "@Component public class A implements Runnable { public void run() { } }").expectSuccess();
        String bytes = new String(Files.readAllBytes(c.out.resolve("t/MainWiring.class")), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertFalse(bytes.contains("java/lang/reflect"));
        assertFalse(bytes.contains("forName"));
    }
}
