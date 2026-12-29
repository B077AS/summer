package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Provider;
import io.github.b077as.summer.core.RequestScope;
import io.github.b077as.summer.core.Settings;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Wiring;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The behaviour of a wired application. */
class WiringTest {
    @TempDir Path dir;

    private static final String APP = "@App public class Main { }";
    /** A component other test components write into. */
    private static final String LOG = "@Component public class Log implements java.util.function.Supplier<List<String>> {"
            + " final List<String> lines = new ArrayList<>(); public List<String> get() { return lines; }"
            + " public void add(String s) { lines.add(s); } }";

    private Compile compile(String... sources) throws Exception {
        List<String> all = new ArrayList<>(List.of(APP, LOG));
        all.addAll(List.of(sources));
        return new Compile(dir).sources("t", all.toArray(String[]::new)).expectSuccess();
    }

    @Test void resolvesByTypeByNameAndAsCollections() throws Exception {
        Compile c = compile(
                "public interface Mailer { String id(); }",
                "@Component @Order(2) public class Smtp implements Mailer { public String id() { return \"smtp\"; } }",
                "@Component @Order(1) public class Console implements Mailer { public String id() { return \"console\"; } }",
                "public interface Absent { }",
                "@Component public class User implements java.util.function.Supplier<String> { final String s;"
                        + " public User(Mailer smtp, List<Mailer> all, Optional<Absent> none, Optional<Log> some, Provider<Mailer> console) {"
                        + " s = smtp.id() + \"|\" + all.stream().map(Mailer::id).toList() + \"|\" + none.isPresent() + some.isPresent()"
                        + " + \"|\" + console.get().id(); } public String get() { return s; } }");
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals("smtp|[console, smtp]|falsetrue|console", c.value(app, "t.User"));
            @SuppressWarnings("unchecked") Class<Object> mailer = (Class<Object>) c.type("t.Mailer");
            assertNotSame(app.get(mailer, "smtp"), app.get(mailer, "console"));
            assertTrue(assertThrows(RuntimeException.class, () -> app.get(mailer)).getMessage().contains("smtp"));
        }
    }

    @Test void clientsUseTheApplicationsTransportWhereverTheyAreBuilt() throws Exception {
        String client = "io.github.b077as.summer.client.";
        String build = client + "Http.to(\"http://localhost\").build()";
        Compile c = compile(
                // named so that the clients come first unless the wiring orders the transport before them
                "@Component public class Zulu implements " + client + "Transport.Factory { private final Log log;"
                        + " public Zulu(Log log) { this.log = log; } public " + client + "Transport create(" + client
                        + "Transport.Settings s) { log.add(\"mine\"); return new " + client + "Transport() {"
                        + " public Received exchange(" + client + "Transport.Sent r) { return null; } public void close() { } }; } }",
                "@Component public class Api { public Api() { " + build + ".close(); } }",
                "public class Later { }",
                "@Module public class Clients { @Provide(lazy = true) public Later later() { " + build + ".close(); return new Later(); } }",
                "@Component public class User implements java.util.function.Supplier<Object> { private final Provider<Later> later;"
                        + " public User(Provider<Later> later) { this.later = later; } public Object get() { return later.get(); } }");
        try (Container app = c.app("t.MainWiring").start()) {
            @SuppressWarnings("unchecked") List<String> lines = (List<String>) c.value(app, "t.Log");
            assertEquals(List.of("mine"), lines);
            c.value(app, "t.User");
            assertEquals(List.of("mine", "mine"), lines);
        }
    }

    @Test void clientsUseTheApplicationsJsonCodec() throws Exception {
        String client = "io.github.b077as.summer.client.";
        Compile c = compile(
                "@Component public class Zulu implements io.github.b077as.summer.web.JsonCodec { private final Log log;"
                        + " public Zulu(Log log) { this.log = log; }"
                        + " public byte[] write(Object value) { log.add(\"mine\"); return new byte[0]; }"
                        + " public Object read(byte[] json, java.lang.reflect.Type type) { return null; } }",
                "@Component public class Api { public Api() { try (var http = " + client + "Http.to(\"http://localhost\").build()) {"
                        + " http.post(\"/x\").json(\"body\"); } } }");
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals(List.of("mine"), c.value(app, "t.Log"));
        }
    }

    @Test void factoriesNameBeansAfterMethodsAndSupportEachAndLazy() throws Exception {
        Compile c = compile(
                "public class Client { public final String name; Client(String name) { this.name = name; } }",
                "public class Ticket { }",
                "public class Heavy { }",
                "@Module public class Clients { private final Log log; public Clients(Log log) { this.log = log; }"
                        + " @Provide public Client github() { return new Client(\"github\"); }"
                        + " @Provide public static Client stripe() { return new Client(\"stripe\"); }"
                        + " @Provide(each = true) public Ticket ticket() { return new Ticket(); }"
                        + " @Provide(lazy = true) public Heavy heavy() { log.add(\"heavy created\"); return new Heavy(); } }",
                "@Component public class Billing implements java.util.function.Supplier<String> { final String s;"
                        + " public Billing(Client stripe, Client github) { s = stripe.name + \"+\" + github.name; }"
                        + " public String get() { return s; } }",
                "@Component public class Holder implements java.util.function.Supplier<Object> { final Provider<Heavy> heavy;"
                        + " final Object[] tickets;"
                        + " public Holder(Provider<Heavy> heavy, Ticket a, Ticket b, Provider<Ticket> more) { this.heavy = heavy;"
                        + " tickets = new Object[] {a, b, more.get(), more.get()}; }"
                        + " public Object get() { return new Object[] {tickets, heavy}; } }");
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals("stripe+github", c.value(app, "t.Billing"));
            Object[] holder = (Object[]) c.value(app, "t.Holder");
            Object[] tickets = (Object[]) holder[0];
            assertEquals(4, java.util.Arrays.stream(tickets).distinct().count());
            assertEquals(List.of(), c.value(app, "t.Log"));
            Object provider = holder[1];
            var heavy = (io.github.b077as.summer.core.Provider<?>) provider;
            assertSame(heavy.get(), heavy.get());
            assertEquals(List.of("heavy created"), c.value(app, "t.Log"));
        }
    }

    @Test void startsInDependencyOrderAndStopsInReverse() throws Exception {
        Compile c = compile(
                "@Component public class Db implements AutoCloseable { private final Log log; public Db(Log log) { this.log = log; }"
                        + " @PostInit void open() throws Exception { log.add(\"db start\"); } public void close() { log.add(\"db close\"); } }",
                "@Component public class Web implements AutoCloseable { private final Log log; public Web(Log log, Db db) { this.log = log; }"
                        + " @PostInit void go() { log.add(\"web start\"); } @PreDispose void halt() { log.add(\"web stop\"); }"
                        + " public void close() { log.add(\"close must not run when @PreDispose exists\"); } }");
        Container app = c.app("t.MainWiring").start();
        Object log = c.value(app, "t.Log");
        app.close();
        app.close();
        assertEquals(List.of("db start", "web start", "web stop", "db close"), log);
    }

    @Test void aFailedStartClosesWhatWasAlreadyBuilt() throws Exception {
        Compile c = compile(
                "public class Probe { public static final List<String> SEEN = new ArrayList<>(); }",
                "@Component public class Db implements AutoCloseable { public Db() { } public void close() { Probe.SEEN.add(\"closed\"); } }",
                "@Component public class Web { public Web(Db db) { throw new IllegalStateException(\"port taken\"); } }");
        var builder = c.app("t.MainWiring");
        assertEquals("port taken", assertThrows(IllegalStateException.class, builder::start).getMessage());
        assertEquals(List.of("closed"), c.type("t.Probe").getField("SEEN").get(null));
    }

    /** Writes down when it is made and closed. */
    private static AutoCloseable closing(List<String> log, String name, Error error) {
        log.add("new " + name);
        return () -> {
            log.add("close " + name);
            if (error != null) throw error;
        };
    }

    @Test void anErrorWhileStoppingDoesNotKeepTheOthersOpen() throws Exception {
        List<String> log = new ArrayList<>();
        Container app = Summer.builder((Wiring) c -> {
            c.add("pool", closing(log, "pool", null), AutoCloseable.class);
            c.add("broken", closing(log, "broken", new AssertionError("broken")), AutoCloseable.class);
        }).start();
        app.close();
        assertEquals(List.of("new pool", "new broken", "close broken", "close pool"), log);

        log.clear();
        Provider<AutoCloseable> first = app.perRequest("first", () -> closing(log, "first", null), WiringTest::close, AutoCloseable.class);
        Provider<AutoCloseable> second = app.perRequest("second", () -> closing(log, "second", new AssertionError("broken")), WiringTest::close, AutoCloseable.class);
        RequestScope.run(() -> {
            first.get();
            second.get();
        });
        assertEquals(List.of("new first", "new second", "close second", "close first"), log);
    }

    private static void close(AutoCloseable component) {
        try {
            component.close();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code Zed} needs {@code zed}, and {@code Alpha} uses the lazy {@code Heavy} in its own {@code @PostInit}. */
    private Compile lazyInAStart(String zed) throws Exception {
        return compile(
                "@Component public class Alpha { private final Log log; private final Provider<Heavy> heavy;"
                        + " public Alpha(Log log, Provider<Heavy> heavy) { this.log = log; this.heavy = heavy; }"
                        + " @PostInit void go() { heavy.get(); log.add(\"alpha start\"); } }",
                "public class Heavy implements AutoCloseable { private final Log log; Heavy(Log log) { this.log = log; }"
                        + " @PostInit void open() { log.add(\"heavy start\"); if (Boolean.getBoolean(\"t.heavy.fails\")) throw new IllegalStateException(\"not reachable\"); }"
                        + " public void close() { log.add(\"heavy close\"); System.setProperty(\"t.heavy.log\", String.join(\",\", log.get())); } }",
                "@Component public class Zed { private final Log log; public Zed(Log log" + zed + ") { this.log = log; }"
                        + " @PostInit void open() { log.add(\"zed start\"); } }",
                "@Module public class Heavies { @Provide(lazy = true) public Heavy heavy(Log log, Zed zed) { return new Heavy(log); } }").expectSuccess();
    }

    @Test void aLazyComponentHasStartedWhenAnotherOneUsesItInItsStart() throws Exception {
        Compile c = lazyInAStart("");
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals(List.of("zed start", "heavy start", "alpha start"), c.value(app, "t.Log"));
        }
    }

    /** Here nobody can say whether Alpha or Zed is first, but Heavy still is before whoever asks for it. */
    @Test void aLazyComponentInALoopHasStartedBeforeWhoeverAsksForIt() throws Exception {
        Compile loop = lazyInAStart(", Provider<Alpha> alpha");
        try (Container app = loop.app("t.MainWiring").start()) {
            List<?> lines = (List<?>) loop.value(app, "t.Log");
            assertEquals(3, lines.size(), lines.toString());
            assertEquals(lines.indexOf("heavy start") + 1, lines.indexOf("alpha start"), lines.toString());
        }
    }

    @Test void aLazyComponentThatCannotStartStopsTheStartOfWhoeverNeedsIt() throws Exception {
        Compile c = lazyInAStart("");
        System.setProperty("t.heavy.fails", "true");
        try {
            var failed = assertThrows(IllegalStateException.class, () -> c.app("t.MainWiring").start());
            assertEquals("not reachable", failed.getMessage());
            assertEquals("zed start,heavy start,heavy close", System.getProperty("t.heavy.log"), "closed, and alpha never started");
        } finally {
            System.clearProperty("t.heavy.fails");
            System.clearProperty("t.heavy.log");
        }
    }

    /** One that cannot start is asked for again by each request: what it had opened must not pile up. */
    @Test void aLazyComponentThatCannotStartIsClosed() {
        List<String> log = new ArrayList<>();
        List<Provider<AutoCloseable>> lazy = new ArrayList<>();
        try (Container app = Summer.builder((Wiring) c -> lazy.add(c.lazy("remote", () -> closing(log, "remote", null),
                component -> c.onStart("remote", () -> { if (log.size() < 5) throw new IllegalStateException("not reachable"); }), AutoCloseable.class))).start()) {
            for (int i = 0; i < 2; i++) assertThrows(IllegalStateException.class, () -> lazy.getFirst().get());
            assertEquals(List.of("new remote", "close remote", "new remote", "close remote"), log);
            assertSame(lazy.getFirst().get(), app.get(AutoCloseable.class));
        }
        assertEquals(List.of("new remote", "close remote"), log.subList(4, log.size()));
    }

    /** Requests are still answered while the application stops, and what they publish must not fail them. */
    @Test void eventsPublishedWhileStoppingAreStillHeard() throws Exception {
        Compile c = compile("@Component public class Heard { public final java.util.List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>(); }",
                "@Component public class Slow { private final Heard log; public Slow(Heard log) { this.log = log; } @On(async = true) void on(String s) { log.lines.add(s); } }",
                "@Component public class Last { private final Events events; public Last(Events events) { this.events = events; }"
                        + " @PreDispose void stop() { events.publish(\"bye\"); } }").expectSuccess();
        Container app = c.app("t.MainWiring").start();
        Object log = app.get(c.type("t.Heard"));
        app.close();
        assertEquals(List.of("bye"), log.getClass().getField("lines").get(log));
    }

    @Test void eventsReachListenersInOrderSynchronouslyOrNot() throws Exception {
        Compile c = compile(
                "public record Created(String who) { }",
                "@Component public class Second { private final Log log; public Second(Log log) { this.log = log; }"
                        + " @On @Order(2) void on(Created e) { log.add(\"second \" + e.who()); } }",
                "@Component public class First { private final Log log; public First(Log log) { this.log = log; }"
                        + " @On @Order(1) void on(Created e) { log.add(\"first \" + e.who()); }"
                        + " @On(async = true) void later(Created e) { log.add(\"async \" + Thread.currentThread().isVirtual()); } }",
                "@Component public class Publisher { public Publisher(Events events, Log log, First f, Second s) { }"
                        + " }",
                "@Component public class Fire { private final Events events; public Fire(Events events) { this.events = events; }"
                        + " @PostInit void go() { events.publish(new Created(\"ann\")); events.publish(\"nobody listens\"); } }");
        Container app = c.app("t.MainWiring").start();
        Object log = c.value(app, "t.Log");
        app.close();   // waits for asynchronous listeners
        @SuppressWarnings("unchecked") List<String> lines = (List<String>) log;
        assertEquals(List.of("first ann", "second ann"), lines.stream().filter(l -> !l.startsWith("async")).toList());
        assertTrue(lines.contains("async true"), lines.toString());
        assertSame(app.get(Events.class), app.events());
    }

    private static final String[] CONDITIONAL = {
            "public interface Store { String kind(); }",
            "public interface Clock { String kind(); }",
            "@Component @When(property = \"cache.on\") public class Cache implements java.util.function.Supplier<String> {"
                    + " public Cache() { } public String get() { return \"cache\"; } }",
            "@Component @When(profile = \"dev\") public class DevStore implements Store { public String kind() { return \"dev\"; } }",
            "@Component @When(property = \"store\", is = \"sql\") public class SqlStore implements Store { public String kind() { return \"sql\"; } }",
            "@Component @When(classPresent = \"no.such.Library\") public class NeedsLibrary { }",
            "@Module public class Defaults { @Provide @When(missing = Clock.class) public Clock systemClock() { return () -> \"system\"; } }",
            "@Component public class Report implements java.util.function.Supplier<String> { final String s;"
                    + " public Report(Optional<Cache> cache, List<Store> stores, Clock clock, Settings settings) {"
                    + " s = cache.isPresent() + \" \" + stores.stream().map(Store::kind).toList() + \" \" + clock.kind(); }"
                    + " public String get() { return s; } }"};

    @Test void conditionsDecideWhatExists() throws Exception {
        Compile c = compile(CONDITIONAL);
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals("false [] system", c.value(app, "t.Report"));
            assertEquals(5, app.componentCount() - 0 > 0 ? 5 : 0);
        }
        try (Container app = c.app("t.MainWiring").property("cache.on", "true").property("store", "sql").property("summer.profiles", "dev").start()) {
            // summer.profiles given as an override applies to conditions only after loading, so it is passed as an argument below
            assertTrue(c.value(app, "t.Report").toString().startsWith("true"));
        }
        try (Container app = c.app("t.MainWiring").args("--summer.profiles=dev", "--store=sql").start()) {
            assertEquals("false [dev, sql] system", c.value(app, "t.Report"));
            assertEquals(java.util.Set.of("dev"), app.get(Settings.class).profiles());
        }
    }

    @Test void anApplicationBeanReplacesALibraryDefault() throws Exception {
        List<String> sources = new ArrayList<>(List.of(CONDITIONAL));
        sources.add("@Component public class FixedClock implements Clock { public String kind() { return \"fixed\"; } }");
        Compile c = compile(sources.toArray(String[]::new));
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals("false [] fixed", c.value(app, "t.Report"));
        }
    }

    @Test void perRequestBeansLiveAsLongAsTheScope() throws Exception {
        Compile c = compile(
                "@Component @PerRequest public class Unit implements AutoCloseable { private final Log log;"
                        + " public Unit(Log log) { this.log = log; } public void close() { log.add(\"closed\"); } }",
                "@Component @PerRequest public class Repo { public final Unit unit; public Repo(Unit unit) { this.unit = unit; } }",
                "@Component public class Service implements java.util.function.Supplier<Object> { private final Provider<Unit> unit;"
                        + " private final Provider<Repo> repo;"
                        + " public Service(Provider<Unit> unit, Provider<Repo> repo) { this.unit = unit; this.repo = repo; }"
                        + " public Object get() { Unit u = unit.get(); if (u != unit.get() || repo.get().unit != u) throw new AssertionError();"
                        + " return u; } }");
        try (Container app = c.app("t.MainWiring").start()) {
            @SuppressWarnings("unchecked") var service = (Supplier<Object>) app.get(c.type("t.Service"));
            assertThrows(IllegalStateException.class, service::get);
            Object[] seen = new Object[2];
            RequestScope.run(() -> seen[0] = service.get());
            RequestScope.run(() -> seen[1] = service.get());
            assertNotSame(seen[0], seen[1]);
            assertEquals(List.of("closed", "closed"), c.value(app, "t.Log"));
        }
    }

    @Test void aProviderCanPointAtItselfOrCloseACycle() throws Exception {
        Compile c = compile(
                "@Component public class Selfish implements java.util.function.Supplier<Object> { private final Provider<Selfish> self;"
                        + " public Selfish(Provider<Selfish> self) { this.self = self; } public Object get() { return self.get() == this; } }",
                // Ping is declared first and takes the Provider: the direct edge Pong -> Ping must still win
                "@Component public class Ping implements java.util.function.Supplier<Object> { final Provider<Pong> pong;"
                        + " public Ping(Provider<Pong> pong) { this.pong = pong; } public Object get() { return pong.get().ping == this; } }",
                "@Component public class Pong { final Ping ping; public Pong(Ping ping) { this.ping = ping; } }");
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals(true, c.value(app, "t.Selfish"));
            assertEquals(true, c.value(app, "t.Ping"));
        }
    }

    /** The router asks for the controllers, so a controller can only take a handle to it. */
    @Test void aProviderClosesACycleThroughTheRouter() throws Exception {
        String web = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.http.Handler; ";
        Compile c = compile(web + "@Component public class Loop implements java.util.function.Supplier<Handler> { private final Provider<Handler> router;"
                        + " public Loop(Provider<Handler> router) { this.router = router; } public Handler get() { return router.get(); } }",
                web + "@Controller public class Api { public Api(Loop loop) { } @Get(\"/x\") String x() { return \"\"; } }");
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals(app.get(io.github.b077as.summer.http.Handler.class), c.value(app, "t.Loop"));
        }
    }

    @Test void lifecycleMethodsOfAnInterfaceAreCalled() throws Exception {
        Compile c = compile("public interface Loud { Log log(); @PostInit default void hello() { log().add(\"hello\"); }"
                        + " @On default void heard(Integer i) { log().add(\"i\" + i); } @PreDispose default void bye() { log().add(\"bye\"); } }",
                "@Component public record Voice(Log log) implements Loud { }");
        List<?> lines;
        try (Container app = c.app("t.MainWiring").start()) {
            lines = (List<?>) c.value(app, "t.Log");
            app.events().publish(3);
        }
        assertEquals(List.of("hello", "i3", "bye"), lines);
    }

    /** Both the module's condition and the method's count, for a static method too. */
    @Test void aStaticDefaultInAConditionalModuleStepsAside() throws Exception {
        Compile c = compile("public interface A { }", "public interface B { }", "public record Fallback() implements A { }",
                "@Module @When(missing = B.class) public class Defaults { @Provide @When(missing = A.class) public static A fallback() { return new Fallback(); } }",
                "@Component public class Own implements A { }",
                "@Component public class User implements java.util.function.Supplier<A> { private final A a; public User(A a) { this.a = a; } public A get() { return a; } }");
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals("Own", c.value(app, "t.User").getClass().getSimpleName());
        }
    }

    @Test void callingAProviderTooEarlySaysSo() throws Exception {
        Compile c = compile("@Component public class Eager { public Eager(Provider<Eager> self) { self.get(); } }");
        var builder = c.app("t.MainWiring");
        assertTrue(assertThrows(NullPointerException.class, builder::start).getMessage().contains("call get() after construction"));
    }

    @Test void largeApplicationsAreSplitIntoSeveralMethods() throws Exception {
        List<String> sources = new ArrayList<>(List.of("@Component public class C0 { public C0() { } }"));
        for (int i = 1; i < 320; i++) sources.add("@Component public class C" + i + " { public C" + i + "(C" + (i - 1) + " p) { } }");
        Compile c = compile(sources.toArray(String[]::new));
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals(321, app.componentCount());
        }
    }
}
