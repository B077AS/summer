package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.ConfigException;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.redis.Redis;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @Cached} and {@code @Forgets}, in memory and, with {@code -Dsummer.test.redis=<url>}, between servers. */
@Timeout(60)
public class CachedTest {
    @TempDir Path dir;

    /** Each load of the applications the tests compile, and what a test does during one. */
    public static final AtomicInteger LOADS = new AtomicInteger();
    public static volatile String stored = "";
    public static volatile Runnable during = () -> { };
    public static final List<String> LOG = new CopyOnWriteArrayList<>();

    public static String load() {
        LOADS.incrementAndGet();
        String now = stored;
        during.run();
        return now;
    }

    @BeforeEach void forget() {
        LOADS.set(0);
        stored = "first";
        during = () -> { };
        LOG.clear();
    }

    private static final String APP = "@App public class Main { }";
    private static final String REDIS_APP = "@App @Use(io.github.b077as.summer.redis.Redis.class) public class Main { }";
    private static final String PRODUCT = "public record Product(long id, String name, List<String> tags) { }";
    private static final String SHOP = """
            @Component
            public class Shop {
                @Cached("1m") public Product product(long id) { return new Product(id, CachedTest.load(), List.of("a", "b")); }
                @Cached("1m") public Optional<Product> found(long id) {
                    String name = CachedTest.load();
                    return name.isEmpty() ? Optional.empty() : Optional.of(new Product(id, name, List.of()));
                }
                @Cached("1m") public String text(String key, Color color, List<Integer> sizes) { return CachedTest.load(); }
                @Cached("1m") public String single(String key) { return CachedTest.load().isEmpty() ? null : CachedTest.stored; }
                @Cached("1m") public String several(List<String> keys) { return CachedTest.load(); }
                @Cached("50ms") public int brief() { CachedTest.load(); return 7; }
                @Cached("1m") public List<Product> all() { return List.of(new Product(1, CachedTest.load(), List.of())); }
                @Cached(value = "1m", max = 50) public String few(int n) { return CachedTest.load(); }
                @Cached("1m") public String failing(int n) throws java.io.IOException { CachedTest.load(); throw new java.io.IOException("no " + n); }
                @Cached("1m") public long self(long n) { CachedTest.load(); return CachedTest.LOADS.get() > 2 ? 0 : self(n) + 1; }
                public Product within(long id) { return product(id); }

                @Forgets("product") public void rename(long id, String to) { CachedTest.stored = to; }
                @Forgets({"product", "found"}) public Product save(Product product) { CachedTest.stored = product == null ? "none" : product.name(); return product; }
                @Forgets("product") public void broken(long id) { CachedTest.stored = "broken"; throw new IllegalStateException("on purpose"); }
                @Forgets(value = {"product", "all", "text"}, all = true) public void clear() { }
                @Forgets("brief") public void e(String e, int failed) { }
            }""".replace("CachedTest", CachedTest.class.getName());
    private static final String COLOR = "public enum Color { RED, BLUE }";

    private Compile compile(String... sources) throws Exception { return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", sources); }

    private Container start(Compile c, String... properties) throws Exception {
        Summer.Builder app = c.app("t.MainWiring");
        for (int i = 0; i < properties.length; i += 2) app.property(properties[i], properties[i + 1]);
        return app.start();
    }

    private static Object call(Compile c, Container app, String type, String method, Object... arguments) {
        try {
            Object on = app.get(c.type("t." + type));
            Method m = Arrays.stream(on.getClass().getMethods()).filter(x -> x.getName().equals(method) && x.getParameterCount() == arguments.length).findFirst().orElseThrow();
            return m.invoke(on, arguments);
        } catch (InvocationTargetException e) {
            throw CachedTest.<RuntimeException>same(e.getCause());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E same(Throwable e) throws E { throw (E) e; }

    private static void until(BooleanSupplier what) throws InterruptedException {
        for (int i = 0; i < 1000 && !what.getAsBoolean(); i++) Thread.sleep(5);
        assertTrue(what.getAsBoolean());
    }

    // ---------------------------------------------------------------- in memory

    @Test void whatItReturnedIsReturnedAgain() throws Exception {
        Compile c = compile(APP, PRODUCT, SHOP, COLOR).expectSuccess();
        try (Container app = start(c)) {
            Object first = call(c, app, "Shop", "product", 1L);
            assertSame(first, call(c, app, "Shop", "product", 1L));
            assertSame(first, call(c, app, "Shop", "within", 1L), "calls from inside too");
            assertEquals(1, LOADS.get());
            assertNotSame(first, call(c, app, "Shop", "product", 2L));
            assertEquals(2, LOADS.get());

            Object red = c.type("t.Color").getEnumConstants()[0];
            Object blue = c.type("t.Color").getEnumConstants()[1];
            LOADS.set(0);
            List<Integer> sizes = new ArrayList<>(List.of(1));
            call(c, app, "Shop", "text", "a", red, sizes);
            call(c, app, "Shop", "text", "a", red, List.of(1));
            assertEquals(1, LOADS.get());
            sizes.add(2);
            call(c, app, "Shop", "text", "a", red, sizes);
            call(c, app, "Shop", "text", "a", blue, List.of(1));
            call(c, app, "Shop", "text", null, red, List.of(1));
            call(c, app, "Shop", "text", "~", red, List.of(1));
            call(c, app, "Shop", "text", "a", null, null);
            assertEquals(6, LOADS.get(), "a list that was changed is another one");
            LOADS.set(0);
            call(c, app, "Shop", "several", List.of("a", "b"));
            call(c, app, "Shop", "several", List.of("a\",\"b"));
            call(c, app, "Shop", "several", List.of());
            call(c, app, "Shop", "several", (Object) null);
            call(c, app, "Shop", "several", Arrays.asList((Object) null));
            assertEquals(5, LOADS.get());
        }
    }

    /** JSON reads and writes them by reflection, and no route names them. */
    @Test void aNativeImageKnowsWhatIsKept() throws Exception {
        String carts = "import io.github.b077as.summer.redis.*; @Component public class Carts { private final Values<Cart> carts;"
                + " Carts(Redis redis) { carts = redis.values(\"cart\", Cart.class, Redis.FOREVER); } }";
        Compile c = compile(REDIS_APP, PRODUCT, SHOP, COLOR, "public record Cart(List<Line> lines) { }", "public record Line(String text) { }", carts).expectSuccess();
        String hints = java.nio.file.Files.readString(c.out.resolve("META-INF/native-image/summer/t.MainWiring/reflect-config.json"));
        for (String type : List.of("t.Product", "t.Cart", "t.Line")) assertTrue(hints.contains("\"" + type + "\""), type + " is not in " + hints);
    }

    @Test void switchedOffTheMethodsRun() throws Exception {
        Compile c = compile(APP, PRODUCT, SHOP, COLOR).expectSuccess();
        try (Container app = start(c, "cache.enabled", "false")) {
            for (int i = 0; i < 3; i++) call(c, app, "Shop", "product", 1L);
            assertEquals(3, LOADS.get());
            call(c, app, "Shop", "rename", 1L, "x");
            call(c, app, "Shop", "clear");
        }
    }

    @Test void oneAndAllOfAnother() throws Exception {
        Compile c = compile(APP, PRODUCT, SHOP.replace("@Forgets(\"product\") public void rename", "@Forgets(\"product\") @Forgets(value = \"all\", all = true) public void rename"),
                COLOR).expectSuccess();
        try (Container app = start(c)) {
            for (long id = 1; id < 3; id++) call(c, app, "Shop", "product", id);
            call(c, app, "Shop", "all");
            LOADS.set(0);
            call(c, app, "Shop", "rename", 1L, "x");
            call(c, app, "Shop", "product", 2L);
            assertEquals(0, LOADS.get());
            call(c, app, "Shop", "product", 1L);
            call(c, app, "Shop", "all");
            assertEquals(2, LOADS.get());
        }
        String twice = "public class Out { @Forgets(\"a\") @Forgets(\"b\") public void change() { } }";
        assertTrue(compile(APP, twice).errors().contains("nothing would act on @Forgets here"));
    }

    @Test void nothingAndErrorsAreNotKept() throws Exception {
        Compile c = compile(APP, PRODUCT, SHOP, COLOR).expectSuccess();
        try (Container app = start(c)) {
            stored = "";
            assertEquals(Optional.empty(), call(c, app, "Shop", "found", 1L));
            assertEquals(null, call(c, app, "Shop", "single", "x"));
            stored = "now";
            assertTrue(call(c, app, "Shop", "found", 1L).toString().contains("now"));
            assertEquals("now", call(c, app, "Shop", "single", "x"));
            LOADS.set(0);
            for (int i = 0; i < 2; i++) assertEquals("no 1", assertThrows(IOException.class, () -> call(c, app, "Shop", "failing", 1)).getMessage());
            assertEquals(2, LOADS.get());
        }
    }

    @Test void itEndsAndItIsLimited() throws Exception {
        Compile c = compile(APP, PRODUCT, SHOP, COLOR).expectSuccess();
        try (Container app = start(c)) {
            assertEquals(7, call(c, app, "Shop", "brief"));
            Thread.sleep(80);
            call(c, app, "Shop", "brief");
            assertEquals(2, LOADS.get());
            LOADS.set(0);
            for (int i = 0; i < 500; i++) call(c, app, "Shop", "few", i);
            assertEquals(500, LOADS.get());
            for (int i = 0; i < 500; i++) call(c, app, "Shop", "few", i);
            assertTrue(LOADS.get() > 940, "at most 50 are kept: " + LOADS);
            int before = LOADS.get();
            call(c, app, "Shop", "few", 499);
            assertEquals(before, LOADS.get(), "the last one is there");
        }
    }

    @Test void manyAtOnceLoadItOnce() throws Exception {
        Compile c = compile(APP, PRODUCT, SHOP, COLOR).expectSuccess();
        during = () -> sleep(100);
        try (Container app = start(c); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Object>> all = new ArrayList<>();
            for (int i = 0; i < 200; i++) all.add(threads.submit(() -> call(c, app, "Shop", "product", 1L)));
            for (Future<Object> f : all) assertSame(all.getFirst().get(), f.get());
            assertEquals(1, LOADS.get());
        }
    }

    /** It asks for itself, or for another that asks for it: nobody waits for ever. */
    @Test void itMayNeedItself() throws Exception {
        String ring = """
                @Component
                public class Ring {
                    @Cached("1m") public String a(int n) { %1$s.load(); return n == 0 ? "a" : "a" + b(n - 1); }
                    @Cached("1m") public String b(int n) { %1$s.load(); return n == 0 ? "b" : "b" + a(n - 1); }
                    @Cached("1m") public String left() { %1$s.load(); return "left" + (Thread.currentThread().getName().equals("l") ? right() : ""); }
                    @Cached("1m") public String right() { %1$s.load(); return "right" + (Thread.currentThread().getName().equals("r") ? left() : ""); }
                }""".formatted(CachedTest.class.getName());
        Compile c = compile(APP, PRODUCT, SHOP, COLOR, ring).expectSuccess();
        try (Container app = start(c)) {
            assertEquals(2L, call(c, app, "Shop", "self", 8L));
            assertEquals("abababa", call(c, app, "Ring", "a", 6));
            // each holds what the other needs
            CountDownLatch both = new CountDownLatch(2);
            during = () -> {
                both.countDown();
                sleep(100);
            };
            Thread l = Thread.ofVirtual().name("l").start(() -> call(c, app, "Ring", "left"));
            Thread r = Thread.ofVirtual().name("r").start(() -> call(c, app, "Ring", "right"));
            assertTrue(l.join(java.time.Duration.ofSeconds(10)) && r.join(java.time.Duration.ofSeconds(10)));
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test void whatIsForgottenIsLoadedAgain() throws Exception {
        Compile c = compile(APP, PRODUCT, SHOP, COLOR).expectSuccess();
        try (Container app = start(c)) {
            Object other = call(c, app, "Shop", "product", 2L);
            forgetting(c, app, app);
            assertSame(other, call(c, app, "Shop", "product", 2L), "only that one");
            call(c, app, "Shop", "clear");
            assertNotSame(other, call(c, app, "Shop", "product", 2L));
        }
    }

    private void forgetting(Compile c, Container app, Container reads) throws Exception {
        assertName("first", c, reads);
        call(c, app, "Shop", "rename", 1L, "second");
        assertName("second", c, reads);
        Object third = c.type("t.Product").getConstructors()[0].newInstance(1L, "third", List.of());
        call(c, app, "Shop", "found", 1L);
        call(c, app, "Shop", "save", third);
        assertName("third", c, reads);
        assertTrue(call(c, app, "Shop", "found", 1L).toString().contains("third"));
        assertThrows(IllegalStateException.class, () -> call(c, app, "Shop", "broken", 1L));
        assertName("broken", c, reads);
        call(c, app, "Shop", "save", (Object) null);
        assertName("broken", c, reads);
    }

    private void assertName(String name, Compile c, Container app) throws InterruptedException {
        until(() -> call(c, app, "Shop", "product", 1L).toString().contains("name=" + name + ","));
    }

    /** What was read before a change must not be stored after it. */
    @Test void aLoadThatIsOvertakenIsNotKept() throws Exception {
        Compile c = compile(APP, PRODUCT, SHOP, COLOR).expectSuccess();
        for (String how : List.of("rename", "clear")) {
            forget();
            try (Container app = start(c)) {
                during = () -> {
                    during = () -> { };
                    if (how.equals("rename")) call(c, app, "Shop", "rename", 1L, "second");
                    else {
                        stored = "second";
                        call(c, app, "Shop", "clear");
                    }
                };
                assertTrue(call(c, app, "Shop", "product", 1L).toString().contains("first"));
                assertTrue(call(c, app, "Shop", "product", 1L).toString().contains("second"), how);
            }
        }
    }

    // ---------------------------------------------------------------- transactions

    private static final String NOTES = """
            import io.github.b077as.summer.data.*;
            @Component
            public class Notes {
                private final Db db;
                public Notes(Db db) { this.db = db; }
                @Cached("1m") public String note(long id) { %1$s.load(); return db.sql("select text from note where id = :id").bind("id", id).one(String.class); }
                @Tx(readOnly = true) public String reading(long id) { return note(id); }
                @Tx @Forgets("note") public void change(long id, String text) {
                    db.sql("update note set text = :text where id = :id").bind("text", text).bind("id", id).update();
                    %1$s.LOG.add("inside " + note(id));
                    if (text.equals("undo")) throw new IllegalStateException("undo");
                }
                @Tx @Forgets("note") public void tell(long id, String text) {
                    db.sql("update note set text = :text where id = :id").bind("text", text).bind("id", id).update();
                    io.github.b077as.summer.data.Transaction.afterCommit(() -> %1$s.LOG.add("told " + note(id)));
                }
                @Tx public void aroundTell(long id, String text) { tell(id, text); }
                @Cached("1m") public String many(java.util.List<Long> ids) { %1$s.load(); return "x"; }
                @Tx @Forgets("many") public void edit(java.util.List<Long> ids) { }
                @Tx public void reuse(java.util.List<Long> ids) {
                    edit(ids);
                    ids.clear();
                }
                @Tx public void around(long id, String text) {
                    change(id, text);
                    %1$s.LOG.add("around " + note(id));
                    %1$s.during.run();
                }
            }""".formatted(CachedTest.class.getName());

    @Test void aTransactionForgetsWhenItHasCommitted() throws Exception {
        String url = "jdbc:h2:mem:c" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (var db = java.sql.DriverManager.getConnection(url); var s = db.createStatement()) {
            s.execute("create table note (id bigint primary key, text varchar(50))");
            s.execute("insert into note values (1, 'one')");
        }
        Compile c = compile("@App @Use(io.github.b077as.summer.data.Database.class) public class Main { }", NOTES).expectSuccess();
        try (Container app = start(c, "db.url", url, "db.user", "", "db.password", "")) {
            assertEquals("one", call(c, app, "Notes", "note", 1L));
            assertEquals("one", call(c, app, "Notes", "reading", 1L));
            assertEquals(1, LOADS.get(), "one that only reads may use it");
            assertThrows(IllegalStateException.class, () -> call(c, app, "Notes", "change", 1L, "undo"));
            assertEquals(List.of("inside undo"), LOG, "it sees its own changes");
            assertEquals("one", call(c, app, "Notes", "note", 1L));
            assertEquals(3, LOADS.get(), "it failed, so to be sure it is loaded again");
            LOG.clear();
            during = () -> LOG.add("others " + other(() -> call(c, app, "Notes", "note", 1L)));
            // loads run it too, so only in around
            Runnable others = during;
            during = () -> { };
            AtomicInteger calls = new AtomicInteger();
            during = () -> {
                if (calls.incrementAndGet() == 3) others.run();     // after the loads of inside and around
            };
            call(c, app, "Notes", "around", 1L, "two");
            assertEquals(List.of("inside two", "around two", "others one"), LOG);
            assertEquals("two", call(c, app, "Notes", "note", 1L));
        }
    }

    /** What waits for the commit, as the listeners of events do, reads what is new. */
    @Test void whatRunsAfterTheCommitReadsWhatIsNew() throws Exception {
        String url = "jdbc:h2:mem:c" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (var db = java.sql.DriverManager.getConnection(url); var s = db.createStatement()) {
            s.execute("create table note (id bigint primary key, text varchar(50))");
            s.execute("insert into note values (1, 'one')");
        }
        Compile c = compile("@App @Use(io.github.b077as.summer.data.Database.class) public class Main { }", NOTES).expectSuccess();
        try (Container app = start(c, "db.url", url, "db.user", "", "db.password", "")) {
            assertEquals("one", call(c, app, "Notes", "note", 1L));
            call(c, app, "Notes", "tell", 1L, "two");
            call(c, app, "Notes", "aroundTell", 1L, "three");
            assertEquals(List.of("told two", "told three"), LOG);
            call(c, app, "Notes", "many", List.of(1L));
            int loads = LOADS.get();
            call(c, app, "Notes", "reuse", new ArrayList<>(List.of(1L)));
            call(c, app, "Notes", "many", List.of(1L));
            assertEquals(loads + 1, LOADS.get(), "the list was changed after it said what to forget");
        }
    }

    private static Object other(java.util.concurrent.Callable<Object> work) {
        try (var one = Executors.newVirtualThreadPerTaskExecutor()) {
            return one.submit(work).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- who is asking

    /** Kept for everybody, so it must not depend on who asks. */
    @Test void whoIsAskingCannotBeAsked() throws Exception {
        String mine = """
                import io.github.b077as.summer.security.Auth;
                import io.github.b077as.summer.web.CurrentSite;
                @Component
                public class Mine {
                    @Cached("1m") public String name() { return deeper(); }
                    private String deeper() { return String.valueOf(Auth.userOrNull()); }
                    @Cached("1m") public String site() { return CurrentSite.current(); }
                }""";
        Compile c = compile(APP, mine).expectSuccess();
        try (Container app = start(c)) {
            for (String method : List.of("name", "site")) {
                assertTrue(assertThrows(IllegalStateException.class, () -> call(c, app, "Mine", method)).getMessage().contains("inside a @Cached method"), method);
            }
        }
    }

    // ---------------------------------------------------------------- the build

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            @Cached("1m") public void a() { }                                                                   | returns nothing
            @Cached("1m") private int a() { return 1; }                                                         | cannot be private
            @Cached("1m") public static int a() { return 1; }                                                   | cannot be private
            @Cached("1m") public final int a() { return 1; }                                                    | cannot be private
            @Cached("1m") public <T> T a() { return null; }                                                     | cannot be generic
            @Cached("soon") public int a() { return 1; }                                                        | is not how long
            @Cached("0s") public int a() { return 1; }                                                          | is not how long
            @Cached(value = "1m", max = 0) public int a() { return 1; }                                         | at least 1
            @Cached("1m") public int a(Object o) { return 1; }                                                  | take the parts
            @Cached("1m") public int a(int[] o) { return 1; }                                                   | take the parts
            @Cached("1m") public int a(List<Object> o) { return 1; }                                            | take the parts
            @Cached("1m") public int a() { return 1; } @Cached("1m") public int a(int b) { return 1; }          | different names
            @Cached("1m") @Forgets("b") public int a() { return 1; } @Cached("1m") public int b() { return 1; } | not both
            @Forgets("b") public void a() { }                                                                   | has no @Cached method called b
            @Forgets({}) public void a() { }                                                                    | names no @Cached
            @Cached("1m") public int b(long id) { return 1; } @Forgets("b") public void a() { }                 | has no parameter of that name
            @Cached("1m") public int b(long id) { return 1; } @Forgets("b") public void a(int id) { }           | is int here and long in b
            @Cached("1m") public int b(long id) { return 1; } @Forgets("b") public void a(P one, P two) { }     | could be one.id() or two.id()
            @Cached("1m") public int b(long id) { return 1; } @Forgets("b") private void a(long id) { }         | cannot be private
            """)
    void whatWouldNotWorkDoesNotCompile(String body, String said) throws Exception {
        Compile c = compile(APP, "public record P(long id) { }", "@Component public class C { " + body + " }");
        assertFalse(c.ok);
        assertTrue(c.errors().contains(said), c.errors());
    }

    @Test void onlyInAComponent() throws Exception {
        for (String owner : List.of("public class C { @Cached(\"1m\") public int a() { return 1; } }", "public interface C { @Cached(\"1m\") int a(); }",
                "@Component public final class C { @Cached(\"1m\") public int a() { return 1; } }", "@Component public record C(Settings s) { @Cached(\"1m\") public int a() { return 1; } }")) {
            Compile c = compile(APP, owner);
            assertFalse(c.ok, owner);
            assertTrue(c.errors().contains("nothing would act on @Cached") || c.errors().contains("cannot be final or a record"), c.errors());
        }
        Compile c = compile("@App @Use(M.class) public class Main { }", "@Module public class M { @Provide public C c() { return new C(); } }",
                "@Component public class C { @Cached(\"1m\") public int a() { return 1; } }");
        assertTrue(c.errors().contains("needs it to be a @Component") || c.errors().contains("need it to be a @Component"), c.errors());
    }

    @Test void aComponentThatExistsMoreThanOnceKeepsNothing() throws Exception {
        Compile c = compile(APP, "@Component @PerRequest public class Cart { @Cached(\"1m\") public int total() { return 1; } }");
        assertFalse(c.ok);
        assertTrue(c.errors().contains("is a singleton"), c.errors());
    }

    // ---------------------------------------------------------------- in Redis

    private static String redis() {
        String url = System.getProperty("summer.test.redis");
        Assumptions.assumeTrue(url != null, "no Redis given");
        return url;
    }

    private Container server(Compile c, String prefix, String... more) throws Exception {
        List<String> all = new ArrayList<>(List.of("redis.url", redis(), "redis.prefix", prefix, "cache.store", "redis"));
        for (int i = 0; i < more.length; i += 2) {
            int at = all.indexOf(more[i]);
            if (at < 0) all.addAll(List.of(more[i], more[i + 1]));
            else all.set(at + 1, more[i + 1]);
        }
        return start(c, all.toArray(String[]::new));
    }

    private static String prefix() { return "test-c" + System.nanoTime() + ":"; }

    @Test void serversShareIt() throws Exception {
        redis();
        Compile c = compile(REDIS_APP, PRODUCT, SHOP, COLOR).expectSuccess();
        String prefix = prefix();
        try (Container a = server(c, prefix); Container b = server(c, prefix)) {
            Object first = call(c, a, "Shop", "product", 1L);
            assertEquals(first, call(c, b, "Shop", "product", 1L), "the same, whichever server made it");
            assertSame(call(c, b, "Shop", "product", 1L), call(c, b, "Shop", "product", 1L), "with a copy in each");
            assertEquals(call(c, a, "Shop", "all"), call(c, b, "Shop", "all"));
            assertEquals(call(c, a, "Shop", "found", 5L), call(c, b, "Shop", "found", 5L));
            assertEquals(call(c, a, "Shop", "brief"), 7);
            assertEquals(4, LOADS.get());
            forget();
            call(c, a, "Shop", "clear");
            call(c, a, "Shop", "found", 1L);
            forgetting(c, a, b);
            forget();
            call(c, b, "Shop", "clear");
            forgetting(c, a, a);
            call(c, a, "Shop", "product", 2L);
            call(c, b, "Shop", "product", 2L);
            LOADS.set(0);
            call(c, a, "Shop", "clear");
            call(c, a, "Shop", "product", 2L);
            until(() -> {
                call(c, b, "Shop", "product", 2L);
                return LOADS.get() == 1;
            });
        }
    }

    /** What is forgotten while the application stops has to reach Redis, which is therefore stopped last. */
    @Test void whatIsForgottenWhileStoppingReachesRedis() throws Exception {
        redis();
        String last = """
                @Component public class Last {
                    @Cached("1m") public String text() { %1$s.load(); return "x"; }
                    @Forgets("text") public void changed() { }
                    @PreDispose public void bye() { changed(); }
                }""".formatted(CachedTest.class.getName());
        Compile c = compile(REDIS_APP, last).expectSuccess();
        String prefix = prefix();
        try (Container a = server(c, prefix)) {
            call(c, a, "Last", "text");
        }
        try (Container b = server(c, prefix)) {
            call(c, b, "Last", "text");
            assertEquals(2, LOADS.get(), "the first one forgot it on its way out");
        }
    }

    @Test void allServersLoadItOnce() throws Exception {
        redis();
        Compile c = compile(REDIS_APP, PRODUCT, SHOP, COLOR).expectSuccess();
        String prefix = prefix();
        during = () -> sleep(200);
        try (Container a = server(c, prefix); Container b = server(c, prefix); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Object>> all = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                Container one = i % 2 == 0 ? a : b;
                all.add(threads.submit(() -> call(c, one, "Shop", "product", 1L)));
            }
            for (Future<Object> f : all) assertEquals(all.getFirst().get(), f.get());
            assertEquals(1, LOADS.get());
            // one that fails leaves the way free for the next
            assertThrows(IOException.class, () -> call(c, a, "Shop", "failing", 1));
            long start = System.nanoTime();
            assertThrows(IOException.class, () -> call(c, b, "Shop", "failing", 1));
            assertTrue(System.nanoTime() - start < 2_000_000_000L);
        }
    }

    /** What was forgotten just before a failover can be there again on the new primary: so nothing from before counts there. */
    @Test void afterAFailoverNothingFromBeforeCounts() throws Exception {
        String url = redis();
        Assumptions.assumeTrue(url.startsWith("redis-sentinel://"), "no Sentinel given");
        Compile c = compile(REDIS_APP, PRODUCT, SHOP, COLOR).expectSuccess();
        try (Container a = server(c, prefix())) {
            Object first = call(c, a, "Shop", "product", 1L);
            LOADS.set(0);
            failOver(url);
            for (int i = 0; i < 2000 && LOADS.get() == 0; i++) {
                assertEquals(first, call(c, a, "Shop", "product", 1L));
                Thread.sleep(10);
            }
            assertEquals(1, LOADS.get(), "loaded again, once");
            call(c, a, "Shop", "product", 1L);
            assertEquals(1, LOADS.get());
        }
    }

    /** Asks the first Sentinel of the URL to make a replica the primary. It refuses for a while after the last time. */
    private static void failOver(String url) throws Exception {
        String[] first = url.substring(url.indexOf("//") + 2).split("[,/]")[0].split(":");
        for (int i = 0; i < 60; i++) {
            try (var socket = new java.net.Socket(first[0], Integer.parseInt(first[1]))) {
                socket.getOutputStream().write("SENTINEL FAILOVER mymaster\r\n".getBytes());
                if (socket.getInputStream().read() == '+') return;
            }
            Thread.sleep(500);
        }
        throw new AssertionError("Sentinel does not fail over");
    }

    /** A server read the old value, another changed it, and the first is slow to store. */
    @Test void aLoadThatAnotherServerOvertakesIsNotKept() throws Exception {
        redis();
        Compile c = compile(REDIS_APP, PRODUCT, SHOP, COLOR).expectSuccess();
        for (String how : List.of("rename", "clear")) {
            forget();
            String prefix = prefix();
            try (Container a = server(c, prefix); Container b = server(c, prefix)) {
                during = () -> {
                    during = () -> { };
                    stored = "second";
                    if (how.equals("rename")) call(c, b, "Shop", "rename", 1L, "second");
                    else call(c, b, "Shop", "clear");
                    sleep(100);     // by now a has heard of it
                };
                assertTrue(call(c, a, "Shop", "product", 1L).toString().contains("first"));
                // a first: when b loads it, a hears of that and drops what it has
                assertTrue(call(c, a, "Shop", "product", 1L).toString().contains("second"), how);
                assertTrue(call(c, b, "Shop", "product", 1L).toString().contains("second"), how);
            }
        }
    }

    /** Whatever is changed how often on whatever server: in the end all have the last one. */
    @Test void nobodyKeepsAnOldOne() throws Exception {
        redis();
        String counter = """
                @Component
                public class Count {
                    private static final java.util.concurrent.atomic.AtomicLongArray TRUE = new java.util.concurrent.atomic.AtomicLongArray(10);
                    @Cached("1m") public long value(int key) { return TRUE.get(key); }
                    @Forgets("value") public void more(int key) { TRUE.incrementAndGet(key); }
                    @Forgets(value = "value", all = true) public void moreOfAll() { for (int i = 0; i < 10; i++) TRUE.incrementAndGet(i); }
                    public long truth(int key) { return TRUE.get(key); }
                }""";
        Compile c = compile(REDIS_APP, counter).expectSuccess();
        String prefix = prefix();
        try (Container a = server(c, prefix); Container b = server(c, prefix); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 20; round++) {
                List<Future<?>> all = new ArrayList<>();
                for (int t = 0; t < 16; t++) {
                    Container one = t % 2 == 0 ? a : b;
                    int thread = t;
                    all.add(threads.submit(() -> {
                        for (int i = 0; i < 100; i++) {
                            int key = (i + thread) % 10;
                            if (i % 50 == 49 && thread < 2) call(c, one, "Count", "moreOfAll");
                            else if (i % 7 == thread % 7) call(c, one, "Count", "more", key);
                            else {
                                long before = (long) call(c, one, "Count", "value", key);
                                assertTrue(before <= (long) call(c, one, "Count", "truth", key));
                            }
                        }
                    }));
                }
                for (Future<?> f : all) f.get();
                Thread.sleep(30);
                for (int key = 0; key < 10; key++) {
                    long truth = (long) call(c, a, "Count", "truth", key);
                    assertEquals(truth, call(c, a, "Count", "value", key), "round " + round);
                    assertEquals(truth, call(c, b, "Count", "value", key), "round " + round);
                }
            }
        }
    }

    /** Another version of the application, whose record has other fields, reads nothing of this one's. */
    @Test void anotherVersionLoadsItsOwn() throws Exception {
        redis();
        Compile old = compile(REDIS_APP, PRODUCT, SHOP, COLOR).expectSuccess();
        Compile next = compile(REDIS_APP, PRODUCT.replace("String name", "String name, String extra"), SHOP.replace("(id, ", "(id, \"x\", ").replace("(1, ", "(1, \"x\", ")
                .replace("product.name()", "product.extra()"), COLOR).expectSuccess();
        String prefix = prefix();
        try (Container a = server(old, prefix); Container b = server(next, prefix)) {
            call(old, a, "Shop", "product", 1L);
            assertTrue(call(next, b, "Shop", "product", 1L).toString().contains("extra=first"));
            assertEquals(2, LOADS.get());
        }
    }

    @Test void whatWouldNotComeBackIsNotShared() throws Exception {
        redis();
        String[] types = {
                "public class User { @io.github.b077as.json.annotation.JsonIgnore public String password; }", "password is @JsonIgnore",
                "public class User { private String password; }", "password has no getter",
                "public record User(Object password) { }", "java.lang.Object says too little",
                "public interface User { }", "does not say which class it was",
        };
        for (int i = 0; i < types.length; i += 2) {
            Compile c = compile(REDIS_APP, types[i], "@Component public class Users { @Cached(\"1m\") public User user(long id) { return null; } }").expectSuccess();
            server(c, prefix(), "cache.store", "memory").close();
            String said = assertThrows(ConfigException.class, () -> server(c, prefix())).getMessage();
            assertTrue(said.contains(types[i + 1]), said);
        }
    }

    @Test void theStoreHasToBeThere() throws Exception {
        Compile c = compile(APP, PRODUCT, SHOP, COLOR).expectSuccess();
        assertTrue(assertThrows(ConfigException.class, () -> start(c, "cache.store", "redis")).getMessage().contains("add Redis.class"));
        assertTrue(assertThrows(ConfigException.class, () -> start(c, "cache.store", "other")).getMessage().contains("neither memory nor redis"));
    }

    // ---------------------------------------------------------------- when Redis is away

    /** Between the application and Redis, and can be cut. */
    private static final class Wire implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private final URI to = URI.create(redis());
        private final List<Socket> open = new CopyOnWriteArrayList<>();
        volatile boolean cut;

        Wire() throws IOException {
            Thread.ofPlatform().daemon().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket in = server.accept();
                        if (cut) {
                            in.close();
                            continue;
                        }
                        Socket out = new Socket(to.getHost(), to.getPort() < 0 ? 6379 : to.getPort());
                        open.addAll(List.of(in, out));
                        for (Socket[] way : new Socket[][] {{in, out}, {out, in}}) {
                            Thread.ofPlatform().daemon().start(() -> {
                                try (Socket x = way[0]; Socket y = way[1]) {
                                    x.getInputStream().transferTo(y.getOutputStream());
                                } catch (IOException e) {
                                    // cut
                                }
                            });
                        }
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        String url() { return "redis://127.0.0.1:" + server.getLocalPort(); }

        void cut() throws IOException {
            cut = true;
            for (Socket s : open) s.close();
            open.clear();
        }

        @Override public void close() throws IOException {
            server.close();
            cut();
        }
    }

    @ParameterizedTest @ValueSource(strings = {"rename", "clear"})
    void withoutRedisTheMethodRunsAndNothingOldStays(String how) throws Exception {
        Assumptions.assumeFalse(redis().startsWith("redis-sentinel://") || redis().startsWith("redis-cluster://"), "the wire is put before one server");
        Compile c = compile(REDIS_APP, PRODUCT, SHOP, COLOR).expectSuccess();
        String prefix = prefix();
        try (Wire wire = new Wire(); Container a = server(c, prefix, "redis.url", wire.url(), "redis.timeout", "300ms"); Container b = server(c, prefix)) {
            call(c, a, "Shop", "product", 1L);
            assertTrue(call(c, b, "Shop", "product", 1L).toString().contains("first"));
            wire.cut();
            call(c, b, "Shop", "rename", 1L, "second");
            assertName("second", c, a);
            LOADS.set(0);
            for (int i = 0; i < 3; i++) call(c, a, "Shop", "product", 1L);
            assertEquals(3, LOADS.get(), "nobody would say that it has changed, so nothing is kept");

            assertTrue(call(c, b, "Shop", "product", 1L).toString().contains("second"));
            stored = "third";
            if (how.equals("rename")) call(c, a, "Shop", "rename", 1L, "third");
            else call(c, a, "Shop", "clear");
            assertTrue(call(c, b, "Shop", "product", 1L).toString().contains("second"), "it has not heard of it yet");
            wire.cut = false;
            until(() -> {
                assertFalse(call(c, a, "Shop", "product", 1L).toString().contains("second"), "it knows better");
                return call(c, b, "Shop", "product", 1L).toString().contains("third");
            });
            until(() -> a.get(Redis.class).connected());
            LOADS.set(0);
            for (int i = 0; i < 3; i++) call(c, a, "Shop", "product", 1L);
            assertEquals(0, LOADS.get(), "and shares again");
        }
    }
}
