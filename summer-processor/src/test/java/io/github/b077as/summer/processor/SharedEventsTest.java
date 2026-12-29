package io.github.b077as.summer.processor;

import java.io.IOException;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @Shared}: two servers on one database, and what each of them hears. */
public class SharedEventsTest {
    @TempDir Path dir;

    /** What each server heard, by its name. Public, because the applications the tests compile use it. */
    public static final Map<String, BlockingQueue<String>> HEARD = new ConcurrentHashMap<>();

    public static void heard(String server, String what) { of(server).add(what); }

    private static BlockingQueue<String> of(String server) { return HEARD.computeIfAbsent(server, s -> new LinkedBlockingQueue<>()); }

    private static final String APP = "@App @Use(io.github.b077as.summer.data.Database.class) public class Main { }";
    private static final String POSTED = "@Shared public record Posted(String room, List<Integer> numbers, java.time.Instant at) { }";
    private static final String PLAIN = "public record Plain(String text) { }";
    private static final String TALK = """
            @Component
            public class Talk implements java.util.function.Consumer<String> {
                private final Events events;
                private final String server;
                Talk(Events events, @Config("test.server") String server) { this.events = events; this.server = server; }
                @On void posted(Posted p) {
                    if (p.room().equals("bad " + server)) throw new IllegalStateException("on purpose");
                    SharedEventsTest.heard(server, p.room() + p.numbers() + p.at().toEpochMilli());
                }
                @On void plain(Plain p) { SharedEventsTest.heard(server, "plain " + p.text()); }
                public void accept(String what) {
                    if (what.startsWith("plain ")) events.publish(new Plain(what.substring(6)));
                    else events.publish(new Posted(what, List.of(1, 2), java.time.Instant.ofEpochMilli(5)));
                }
            }""".replace("SharedEventsTest", SharedEventsTest.class.getName());
    private static final String WORK = """
            @Component
            public class Work implements java.util.function.Function<String, String> {
                private final Talk talk;
                private final Texts texts;
                Work(Talk talk, Texts texts) { this.talk = talk; this.texts = texts; }
                public String apply(String what) {
                    if (what.startsWith("read ")) reading(what);
                    else writing(what);
                    return "";
                }
                @Tx void writing(String what) {
                    texts.add(what);
                    talk.accept(what);
                    SharedEventsTest.heard("order", "published");
                    if (what.startsWith("undo")) throw new IllegalStateException("undo");
                }
                @Tx(readOnly = true) void reading(String what) { talk.accept(what); }
            }""".replace("SharedEventsTest", SharedEventsTest.class.getName());

    private Compile compile(String... sources) throws Exception { return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", sources); }

    private Compile talk() throws Exception { return compile(APP, POSTED, PLAIN, TALK).expectSuccess(); }

    private Compile talk(String url) throws Exception { return compile(app(url), POSTED, PLAIN, TALK).expectSuccess(); }

    /** For the events of an application that has both: {@code redis <prefix> <url of its database>}. */
    private static String app(String url) { return url.startsWith("redis ") ? APP.replace("@Use(", "@Use({io.github.b077as.summer.redis.Redis.class, ").replace(".class)", ".class})") : APP; }

    /** An empty database of this kind, without a table of ours. */
    private String url(String kind) throws SQLException {
        if (kind.equals("redis")) {
            Assumptions.assumeTrue(TestDb.server(kind) != null, "no redis given");
            return "redis test-e" + System.nanoTime() + ": " + url("h2");
        }
        String url = switch (kind) {
            case "h2" -> "jdbc:h2:mem:s" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
            case "sqlite" -> "jdbc:sqlite:" + dir.resolve(System.nanoTime() + ".db");
            default -> TestDb.server(kind);
        };
        Assumptions.assumeTrue(url != null, "no " + kind + " given");
        run(url, "DROP TABLE IF EXISTS summer_events", "DROP TABLE IF EXISTS shared_texts", "CREATE TABLE shared_texts (text VARCHAR(100))");
        return url;
    }

    private static void run(String url, String... statements) throws SQLException {
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            for (String sql : statements) s.execute(sql);
        }
    }

    private Container server(Compile c, String url, String name, String... properties) throws Exception {
        HEARD.remove(name);
        Summer.Builder app = c.app("t.MainWiring").property("db.url", url.substring(url.lastIndexOf(' ') + 1)).property("events.store", "database").property("events.poll", "20ms").property("test.server", name);
        if (url.startsWith("redis ")) app.property("events.store", "redis").property("redis.url", TestDb.server("redis")).property("redis.prefix", url.split(" ")[1]);
        for (int i = 0; i < properties.length; i += 2) app.property(properties[i], properties[i + 1]);
        return app.start();
    }

    @SuppressWarnings("unchecked")
    private static void publish(Container server, String what) { server.get(Consumer.class).accept(what); }

    private static String next(String server) throws InterruptedException { return of(server).poll(10, TimeUnit.SECONDS); }

    private static String text(String room) { return room + "[1, 2]5"; }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb", "redis"})
    void everyServerHearsEachOnceAndInOrder(String kind) throws Exception {
        String url = url(kind);
        Compile c = talk(url);
        String odd = "caf\u00e9 \ud83d\ude00 \\ \" ' \n end ";
        try (Container a = server(c, url, "a")) {
            publish(a, "early");
            assertEquals(text("early"), next("a"));
            Thread.sleep(300);
            try (Container b = server(c, url, "b")) {
                publish(a, odd);
                assertEquals(text(odd), next("b"), "not what happened before it was there");
                assertEquals(text(odd), next("a"));
                publish(a, "plain x");
                assertEquals("plain x", next("a"));
                for (int i = 0; i < 700; i++) {
                    publish(a, "a" + i);
                    publish(b, "b" + i);
                }
                for (String server : List.of("a", "b")) {
                    int ofA = 0;
                    int ofB = 0;
                    for (int i = 0; i < 1400; i++) {
                        String heard = next(server);
                        if (text("a" + ofA).equals(heard)) ofA++;
                        else if (text("b" + ofB).equals(heard)) ofB++;
                        else throw new AssertionError(server + " heard " + heard + " after a" + (ofA - 1) + " and b" + (ofB - 1));
                    }
                }
                Thread.sleep(200);
                assertNull(of("a").poll(), "each once");
                assertNull(of("b").poll(), "each once, and what is not @Shared not at all");
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb", "redis"})
    void inATransactionItHappensWithTheCommit(String kind) throws Exception {
        String url = url(kind);
        String texts = "@Component public class Texts { private final Db db; Texts(Db db) { this.db = db; }"
                + " void add(String text) { db.sql(\"insert into shared_texts (text) values (:text)\").bind(\"text\", text).update(); } }";
        Compile c = compile(app(url), POSTED, PLAIN, TALK, "import io.github.b077as.summer.data.*; " + WORK, "import io.github.b077as.summer.data.*; " + texts).expectSuccess();
        try (Container a = server(c, url, "a"); Container _ = server(c, url, "b")) {
            @SuppressWarnings("unchecked") java.util.function.Function<String, String> work = a.get(java.util.function.Function.class);
            assertThrows(IllegalStateException.class, () -> work.apply("undo"));
            work.apply("kept");
            work.apply("read only");
            for (String server : List.of("a", "b")) {
                assertEquals(text("kept"), next(server), "what was rolled back never happened");
                assertEquals(text("read only"), next(server));
            }
            assertNull(of("b").poll());
        }
    }

    /** Ids are given out before a transaction commits: one that comes late must not be jumped over. */
    @ParameterizedTest @ValueSource(strings = {"h2", "postgres", "mysql", "mariadb"})
    void oneThatCommitsLateIsNotMissed(String kind) throws Exception {
        String url = url(kind);
        try (Container _ = server(talk(), url, "a"); Connection late = DriverManager.getConnection(url)) {
            late.setAutoCommit(false);
            insert(late, "other", 1, "t.Posted", "{\"room\":\"late\",\"numbers\":[1,2],\"at\":\"1970-01-01T00:00:00.005Z\"}");
            try (Connection quick = DriverManager.getConnection(url)) {
                insert(quick, "another", 1, "t.Posted", "{\"room\":\"quick\",\"numbers\":[1,2],\"at\":\"1970-01-01T00:00:00.005Z\"}");
            }
            assertEquals(text("quick"), next("a"));
            Thread.sleep(200);
            assertNull(of("a").poll());
            late.commit();
            assertEquals(text("late"), next("a"));
            Thread.sleep(200);
            assertNull(of("a").poll(), "once");
        }
    }

    private static void insert(Connection c, String sender, long number, String name, String data) throws SQLException {
        try (var s = c.prepareStatement("INSERT INTO summer_events (sender, number, name, data) VALUES (?, ?, ?, ?)")) {
            s.setString(1, sender);
            s.setLong(2, number);
            s.setString(3, name);
            s.setString(4, data);
            s.executeUpdate();
        }
    }

    private interface Foreign {
        void insert(String sender, long number, String name, String data) throws Exception;
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "redis"})
    void whatCannotBeHandledDoesNotStopTheNext(String kind) throws Exception {
        String url = url(kind);
        Compile c = talk(url);
        try (Container a = server(c, url, "a"); Container _ = server(c, url, "b")) {
            publish(a, "bad b");
            assertEquals(text("bad b"), next("a"), "the failure of another server is not ours");
            try (Connection by = DriverManager.getConnection(url.substring(url.lastIndexOf(' ') + 1))) {
                Foreign f = !kind.equals("redis") ? (sender, number, name, data) -> insert(by, sender, number, name, data)
                        : (sender, number, name, data) -> a.get(io.github.b077as.summer.redis.Redis.class).run("XADD", url.split(" ")[1] + "summer:events", "*",
                                "s", sender, "n", number, "e", name, "d", data);
                f.insert("x", 1, "t.Posted", "{\"room\":");
                f.insert("x", 2, "java.lang.Runtime", "{}");
                f.insert("x", 3, "t.Posted", "[".repeat(60_000));
                f.insert("x", 4, "t.Plain", "{\"text\":\"not shared\"}");
                f.insert("x", 5, "summer.users", "?");
                f.insert("x", 6, "t.Posted", "{\"room\":\"new\",\"numbers\":[1,2],\"at\":\"1970-01-01T00:00:00.005Z\",\"since version 2\":true}");
                f.insert("x", 6, "t.Posted", "{\"room\":\"twice\",\"numbers\":[],\"at\":\"1970-01-01T00:00:00.005Z\"}");
            }
            publish(a, "good");
            assertEquals(text("new"), next("b"), "a field it does not know is no reason");
            assertEquals(text("good"), next("b"));
        }
    }

    @Test void aLargeOneIsRefusedWhereItIsPublished() throws Exception {
        String url = url("h2");
        Compile c = talk();
        try (Container a = server(c, url, "a"); Container _ = server(c, url, "b")) {
            var e = assertThrows(IllegalArgumentException.class, () -> publish(a, "x".repeat(70_000)));
            assertTrue(e.getMessage().contains("share the id"), e.getMessage());
            publish(a, "y".repeat(60_000));
            assertEquals(text("y".repeat(60_000)), next("b"));
            assertEquals(text("y".repeat(60_000)), next("a"), "the first one happened nowhere");
        }
    }

    /** All that lead to the server, or to each server of a Cluster that redis.url names. */
    private static void closeAllConnections(io.github.b077as.summer.redis.Redis redis) throws IOException {
        String url = System.getProperty("summer.test.redis");
        if (!url.startsWith("redis-cluster://")) {
            redis.run("CLIENT", "KILL", "TYPE", "normal", "SKIPME", "yes");
            return;
        }
        for (String node : url.substring(url.indexOf("//") + 2).split(",")) {
            try (var socket = new java.net.Socket(node.substring(0, node.indexOf(':')), Integer.parseInt(node.substring(node.indexOf(':') + 1)))) {
                socket.getOutputStream().write("CLIENT KILL TYPE normal SKIPME yes\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                socket.getInputStream().read();      // it is done when it answers
            }
        }
    }

    /** The connection that waits for events is another one than that for everything else. */
    @Test void redisCanBeAwayForAWhile() throws Exception {
        String url = url("redis");
        Compile c = talk(url);
        try (Container a = server(c, url, "a", "redis.timeout", "500ms"); Container _ = server(c, url, "b", "redis.timeout", "500ms")) {
            publish(a, "before");
            assertEquals(text("before"), next("b"));
            var redis = a.get(io.github.b077as.summer.redis.Redis.class);
            for (int i = 0; i < 5; i++) {
                closeAllConnections(redis);
                publish(a, "k" + i);
                assertEquals(text("k" + i), next("b"));
            }
            redis.run("DEL", url.split(" ")[1] + "summer:events");
            publish(a, "after");
            assertEquals(text("after"), next("b"), "though the stream is a new one");
            assertNull(of("b").poll(200, TimeUnit.MILLISECONDS), "each once");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb", "redis"})
    void theLastOnesAreSentBeforeItCloses(String kind) throws Exception {
        String url = url(kind);
        Compile c = talk(url);
        try (Container _ = server(c, url, "b")) {
            try (Container a = server(c, url, "a")) {
                for (int i = 0; i < 1000; i++) publish(a, "l" + i);
            }
            for (int i = 0; i < 1000; i++) assertEquals(text("l" + i), next("b"));
        }
    }

    /** It asks at most every five seconds then: what comes sooner was told. */
    @Test void postgresTellsTheOthers() throws Exception {
        String url = url("postgres");
        Compile c = talk();
        try (Container a = server(c, url, "a", "events.poll", "59s"); Container _ = server(c, url, "b", "events.poll", "59s")) {
            Thread.sleep(500);
            for (int i = 0; i < 20; i++) {
                publish(a, "p" + i);
                assertEquals(text("p" + i), of("b").poll(2, TimeUnit.SECONDS));
            }
            run(url, "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE query LIKE 'LISTEN%' AND pid <> pg_backend_pid()");
            Thread.sleep(6500);     // it listens again after five
            of("b").clear();
            for (int i = 0; i < 5; i++) {
                publish(a, "q" + i);
                assertEquals(text("q" + i), of("b").poll(2, TimeUnit.SECONDS));
            }
        }
    }

    @Test void withoutADatabaseItStaysHere() throws Exception {
        Compile c = compile("@App public class Main { }", POSTED, PLAIN, TALK).expectSuccess();
        HEARD.remove("a");
        try (Container a = c.app("t.MainWiring").property("test.server", "a").start()) {
            publish(a, "x");
            assertEquals(text("x"), of("a").poll());
        }
        for (var wrong : Map.of("database", "add Database.class", "blog", "nor the name", "redis", "add Redis.class").entrySet()) {
            var e = assertThrows(RuntimeException.class, () -> c.app("t.MainWiring").property("test.server", "a").property("events.store", wrong.getKey()).start());
            assertTrue(e.getMessage().contains(wrong.getValue()), e.getMessage());
        }
        var e = assertThrows(RuntimeException.class, () -> c.app("t.MainWiring").property("test.server", "a").property("events.poll", "1ms").start());
        assertTrue(e.getMessage().contains("events.poll: from 10ms"), e.getMessage());
    }

    @Test void anyDataSourceWillDo() throws Exception {
        String url = url("h2");
        Compile c = compile("@App @Use(Own.class) public class Main { }", POSTED, PLAIN, TALK,
                "@Module public class Own { private Own() { } @Provide static javax.sql.DataSource dataSource(@Config(\"db.url\") String url) { return "
                        + TestDb.class.getName() + ".at(url); } }").expectSuccess();
        try (Container a = server(c, url, "a"); Container _ = server(c, url, "b")) {
            publish(a, "x");
            assertEquals(text("x"), next("b"));
        }
    }

    @Test void oneOfSeveralDatabasesByItsName() throws Exception {
        String url = url("h2");
        String shop = url("h2");
        Compile c = compile("import io.github.b077as.summer.data.*; @App @Use(Database.class) @Databases(\"shop\") public class Main { }", POSTED, PLAIN, TALK).expectSuccess();
        String[] settings = {"db.shop.url", shop, "events.store", "shop"};
        try (Container a = server(c, url, "a", settings); Container _ = server(c, url, "b", settings)) {
            publish(a, "x");
            assertEquals(text("x"), next("b"));
            run(shop, "SELECT data FROM summer_events");
            assertThrows(SQLException.class, () -> run(url, "SELECT data FROM summer_events"));
        }
    }

    // ---------------------------------------------------------------- sockets

    private static final class Client implements WebSocket.Listener {
        final LinkedBlockingQueue<String> received = new LinkedBlockingQueue<>();
        final WebSocket socket;

        Client(Container app, String path, String cookie) {
            var builder = HttpClient.newHttpClient().newWebSocketBuilder();
            if (cookie != null) builder.header("Cookie", cookie);
            socket = builder.buildAsync(URI.create("ws://127.0.0.1:" + port(app) + path), this).join();
        }

        @Override public CompletionStage<?> onText(WebSocket from, CharSequence data, boolean last) {
            received.add(data.toString());
            from.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket from, int code, String reason) {
            received.add("closed " + code);
            return null;
        }

        String next() throws InterruptedException { return String.valueOf(received.poll(10, TimeUnit.SECONDS)); }
    }

    private static int port(Container app) { return app.get(WebServer.class).port().orElseThrow(); }

    private static final String WEB = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.stomp.*; import io.github.b077as.summer.starter.ServerModule; "
            + "import io.github.b077as.summer.data.Database; ";

    private static final String REDIS = "io.github.b077as.summer.redis.Redis.class, ";

    @ParameterizedTest @ValueSource(strings = {"h2", "redis"})
    void clientsOfEveryServerGetTheMessage(String kind) throws Exception {
        String url = url(kind);
        Compile c = compile(WEB + "@App @Use({" + (kind.equals("redis") ? REDIS : "") + "ServerModule.class, Database.class, Stomp.class}) public class Main { }",
                "@Shared public record Said(String text) { }",
                WEB + "import io.github.b077as.summer.http.WebSocket; @Socket(\"/ws\") public class Chat extends JsonSocket<Integer> { private final Events events; private final Stomp stomp;"
                        + " Chat(Events events, Stomp stomp) { this.events = events; this.stomp = stomp; }"
                        + " protected Integer connected(WebSocket s) { return 7; }"
                        + " @Receive(\"SAY\") void say(String text) { events.publish(new Said(text)); }"
                        + " @Receive(\"NEWS\") void news(String text) { stomp.send(\"/topic/news\", text); }"
                        + " @Receive(\"FACT\") void fact(String text) { stomp.send(\"/topic/news\", new Said(text)); }"
                        + " @On void said(Said event) { send(g -> true, \"SAID\", event); } }").expectSuccess();
        String[] shared = {"server.port", "0", "stomp.shared", "true"};
        try (Container a = server(c, url, "a", shared); Container b = server(c, url, "b", shared)) {
            Client one = new Client(a, "/ws", null);
            Client two = new Client(b, "/ws", null);
            one.socket.sendText("{\"type\":\"SAY\",\"payload\":\"hi\"}", true).join();
            assertEquals("{\"type\":\"SAID\",\"payload\":{\"text\":\"hi\"}}", one.next());
            assertEquals("{\"type\":\"SAID\",\"payload\":{\"text\":\"hi\"}}", two.next());

            List<Client> followers = new ArrayList<>();
            for (Container app : List.of(a, b)) {
                Client f = new Client(app, "/stomp", null);
                f.socket.sendText("CONNECT\naccept-version:1.2\n\n\0", true).join();
                assertTrue(f.next().startsWith("CONNECTED"));
                f.socket.sendText("SUBSCRIBE\nid:1\ndestination:/topic/news\nreceipt:r\n\n\0", true).join();
                assertTrue(f.next().startsWith("RECEIPT"));
                followers.add(f);
            }
            one.socket.sendText("{\"type\":\"NEWS\",\"payload\":\"12:/topic/x\"}", true).join();
            one.socket.sendText("{\"type\":\"FACT\",\"payload\":\"b\"}", true).join();
            for (Client f : followers) {
                String plain = f.next();
                assertTrue(plain.contains("text/plain") && plain.endsWith("\n12:/topic/x\0"), plain);
                String json = f.next();
                assertTrue(json.contains("application/json") && json.endsWith("\n{\"text\":\"b\"}\0"), json);
            }
            Thread.sleep(200);
            for (Client f : followers) assertNull(f.received.poll(), "each once");
        }
        var e = assertThrows(RuntimeException.class, () -> server(c, url, "a", "server.port", "0", "stomp.shared", "true", "events.store", "memory"));
        assertTrue(e.getMessage().contains("needs events.store=database"), e.getMessage());
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "redis"})
    void aLogoutClosesTheSocketsOnEveryServer(String kind) throws Exception {
        String url = url(kind);
        String secured = "import io.github.b077as.summer.security.*; import io.github.b077as.summer.http.SocketHandler; " + WEB;
        Compile c = compile(secured + "@App @Use({" + (kind.equals("redis") ? REDIS : "") + "ServerModule.class, Database.class, FormLogin.class}) public class Main { }",
                secured + "public record Account(String id, String passwordHash) implements User { }",
                secured + "@Component public class Accounts implements UserStore { private final String hash = Passwords.hash(\"secret\");"
                        + " public Optional<Account> byId(String id) { return Optional.of(new Account(id, hash)); }"
                        + " public Optional<Account> byLogin(String login) { return byId(login); } }",
                secured + "@Component public class Ban implements java.util.function.Consumer<String> { private final Users users; Ban(Users users) { this.users = users; }"
                        + " public void accept(String who) { if (who.equals(\"*\")) users.logoutEveryone(); else users.logoutAll(who); } }",
                secured + "@Socket(\"/ws\") public class Ws implements SocketHandler { }").expectSuccess();
        String[] settings = {"server.port", "0", "security.store", kind.equals("redis") ? "redis" : "database", "security.cookie.secure", "false"};
        try (Container a = server(c, url, "a", settings); Container b = server(c, url, "b", settings)) {
            Client ann = new Client(b, "/ws", login(a, "ann"));
            Client bob = new Client(b, "/ws", login(a, "bob"));
            Thread.sleep(300);
            long start = System.nanoTime();
            publish(a, "ann");
            assertTrue(ann.next().startsWith("closed"));
            assertTrue(System.nanoTime() - start < 5_000_000_000L, "not only when it is looked at again anyway");
            Thread.sleep(200);
            assertNull(bob.received.poll());
            publish(a, "*");
            assertTrue(bob.next().startsWith("closed"));
        }
    }

    private static String login(Container app, String user) throws Exception {
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port(app) + "/login"))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString("login=" + user + "&password=secret")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(204, response.statusCode());
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
    }

    // ---------------------------------------------------------------- what does not compile

    private void refused(String main, String event, String why) throws Exception {
        Compile c = compile(main, event);
        assertTrue(!c.ok && c.errors().contains(why), c.errors());
    }

    @Test void whatWouldShareNothingDoesNotCompile() throws Exception {
        String main = "@App public class Main { }";
        refused(main, "@Shared public record Lonely(String text) { }", "no @On method takes a Lonely");
        refused(main, "@Shared public interface Any { }", "stands on the class or record that is published");
        refused(main, "@Shared public abstract class Any { }", "stands on the class or record that is published");
        refused(main, "@Shared public record Of<T>(T what) { }", "cannot stand on a generic type");
        // a listener of what it extends counts
        compile(main, "public interface Any { }", "@Shared public record One(String text) implements Any { }",
                "@Component public class Hears { @On void any(Any event) { } }").expectSuccess();
    }
}
