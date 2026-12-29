package io.github.b077as.summer.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sentinels that are behind, hang, lie or are gone, which real ones cannot be made to be on demand. See {@link SentinelServerTest}. */
@Timeout(60)
class SentinelTest {
    private static String text(String s) { return "$" + s.getBytes(StandardCharsets.UTF_8).length + "\r\n" + s + "\r\n"; }

    private static String map(String... pairs) {
        var out = new StringBuilder("%" + pairs.length / 2 + "\r\n");
        for (String each : pairs) out.append(text(each));
        return out.toString();
    }

    private static String named(String host, String port, String epoch) { return map("name", "mymaster", "ip", host, "port", port, "config-epoch", epoch); }

    private static String pair(String host, String port) { return "*2\r\n" + text(host) + text(port); }

    /** A Sentinel that names what the test says. */
    private static final class Fake implements AutoCloseable {
        final List<Socket> subscribed = new CopyOnWriteArrayList<>();
        final FakeServer server;
        volatile String answer;
        volatile String address;
        volatile String password = "";
        volatile boolean subscribes = true;
        volatile long hangs;

        Fake() throws IOException {
            server = new FakeServer((command, out, socket) -> answer(command, socket));
        }

        private String answer(List<String> command, Socket socket) throws InterruptedException {
            if (hangs > 0) Thread.sleep(hangs);
            return switch (command.getFirst()) {
                case "HELLO" -> {
                    if (!password.isEmpty() && command.size() == 2) yield "-NOAUTH HELLO must be called with the client already authenticated\r\n";
                    if (!password.isEmpty() && !command.getLast().equals(password)) yield "-WRONGPASS invalid username-password pair\r\n";
                    yield map("server", "redis", "version", "8.12.2", "mode", "sentinel");
                }
                case "SUBSCRIBE" -> {
                    if (!subscribes) yield "-NOPERM this user has no permissions to run the 'subscribe' command\r\n";
                    subscribed.add(socket);
                    yield ">3\r\n" + text("subscribe") + text("+switch-master") + ":1\r\n";
                }
                case "SENTINEL" -> command.get(1).equals("MASTER") ? answer : address;
                case "PING" -> "+PONG\r\n";
                default -> "-ERR unknown command\r\n";
            };
        }

        Fake names(FakeServer primary, int epoch) {
            answer = named("127.0.0.1", String.valueOf(primary.port()), String.valueOf(epoch));
            address = pair("127.0.0.1", String.valueOf(primary.port()));
            return this;
        }

        String at() { return "127.0.0.1:" + server.port(); }

        void says(String event, String message) throws IOException {
            for (Socket socket : subscribed) {
                if (socket.isClosed()) continue;
                OutputStream out = socket.getOutputStream();
                out.write((">3\r\n" + text("message") + text(event) + text(message)).getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        }

        @Override public void close() throws IOException { server.close(); }
    }

    private Fake one;
    private Fake two;
    private FakeServer old;
    private FakeServer fresh;

    private static FakeServer primary() throws IOException { return new FakeServer((command, out, socket) -> null); }

    @BeforeEach void start() throws IOException {
        one = new Fake();
        two = new Fake();
        old = primary();
        fresh = primary();
        one.names(old, 1);
        two.names(old, 1);
    }

    @AfterEach void stop() throws IOException {
        one.close();
        two.close();
        old.close();
        fresh.close();
    }

    private String url(String... nodes) {
        return "redis-sentinel://" + (nodes.length == 0 ? one.at() + "," + two.at() : String.join(",", nodes)) + "/mymaster";
    }

    private static Redis redis(String url, String password, String sentinelPassword, long millis) {
        return new Redis(url, "", password, Duration.ofMillis(millis), "", "1MB", "", false, "", sentinelPassword);
    }

    private Redis redis() { return redis(url(), "", "", 2000); }

    private static void await(BooleanSupplier done, long millis) throws InterruptedException {
        long until = System.nanoTime() + millis * 1_000_000;
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "not within " + millis + " ms");
            Thread.sleep(5);
        }
    }

    private static boolean got(FakeServer server, String key) { return server.commands.stream().anyMatch(c -> c.contains(key)); }

    // ---------------------------------------------------------------- finding

    @Test void theyAreAskedAndThePrimaryGetsTheCommands() throws IOException {
        try (Redis redis = redis()) {
            redis.ready();
            assertEquals("OK", redis.run("SET", "a", "b"));
            assertTrue(got(old, "a"));
            assertTrue(one.server.commands.contains(List.of("SENTINEL", "MASTER", "mymaster")));
            assertTrue(one.server.commands.stream().noneMatch(c -> c.getFirst().equals("SET")));
        }
    }

    @Test void eachPasswordGoesOnlyWhereItBelongs() throws IOException {
        one.password = two.password = "of-sentinel";
        try (Redis redis = redis(url(), "of-redis", "of-sentinel", 2000)) {
            redis.ready();
            assertEquals(List.of("HELLO", "3", "AUTH", "default", "of-redis"), old.commands.getFirst());
            assertTrue(one.server.commands.contains(List.of("HELLO", "3", "AUTH", "default", "of-sentinel")));
            assertTrue(one.server.commands.stream().noneMatch(c -> c.contains("of-redis")));
            assertTrue(two.server.commands.stream().noneMatch(c -> c.contains("of-redis")));
            assertTrue(old.commands.stream().noneMatch(c -> c.contains("of-sentinel")));
        }
    }

    @Test void theOneThatKnowsTheMostCounts() throws Exception {
        one.names(old, 3);
        two.names(fresh, 4);
        try (Redis redis = redis()) {
            redis.ready();
            redis.run("SET", "a", "b");
            assertTrue(got(fresh, "a"));
            assertEquals(0, old.connections.get());
        }
    }

    @Test void oneThatIsGoneOrHangsDoesNotDelay() throws IOException {
        int free;
        try (ServerSocket s = new ServerSocket(0)) {
            free = s.getLocalPort();
        }
        two.hangs = 30_000;
        try (Redis redis = redis(url("127.0.0.1:" + free, two.at(), one.at()), "", "", 5000)) {
            long start = System.nanoTime();
            redis.ready();
            long took = (System.nanoTime() - start) / 1_000_000;
            assertTrue(took < 2000, took + " ms");
        }
    }

    @Test void whatIsWrongShowsAtTheStart() throws IOException {
        String good = named("127.0.0.1", "6379", "1");
        String there = pair("127.0.0.1", "6379");
        String no = "does not answer as Sentinel does";
        record Case(String master, String address, String said) { }
        for (Case c : List.of(new Case("-ERR No such master with that name\r\n", "*-1\r\n", "do not know a primary named mymaster"),
                new Case(good, "*-1\r\n", no), new Case("*-1\r\n", there, no), new Case("+OK\r\n", there, no), new Case(map("ip", "127.0.0.1"), there, no),
                new Case(named("127.0.0.1", "6379", "x"), there, no), new Case(good, pair("127.0.0.1", "0"), no), new Case(good, pair("127.0.0.1", "99999"), no),
                new Case(good, pair("evil host\r\n", "6379"), no), new Case(good, pair("a/b", "6379"), no), new Case(good, "*1\r\n$1\r\nx\r\n", no),
                new Case(good, "-NOPERM no\r\n", "NOPERM"))) {
            one.answer = two.answer = c.master;
            one.address = two.address = c.address;
            try (Redis redis = redis()) {
                String said = assertThrows(RedisException.class, redis::ready).getMessage();
                assertTrue(said.contains("primary mymaster") && said.contains(c.said), said);
            }
        }
        try (Redis redis = redis(url(old.url().substring("redis://".length())), "", "", 1000)) {
            String said = assertThrows(RedisException.class, redis::ready).getMessage();
            assertTrue(said.contains("is not a Sentinel"), said);
        }
        one.password = "right";
        try (Redis redis = redis(url(one.at()), "", "", 1000)) {
            assertTrue(assertThrows(RedisException.class, redis::ready).getMessage().contains("set redis.sentinel.password"));
        }
        try (Redis redis = redis(url(one.at()), "", "wrong", 1000)) {
            String said = assertThrows(RedisException.class, redis::ready).getMessage();
            assertTrue(said.contains("does not accept redis.sentinel.user") && !said.contains("wrong"), said);
        }
        one.close();
        two.close();
        try (Redis redis = redis(url(), "", "", 500)) {
            assertTrue(assertThrows(RedisException.class, redis::ready).getMessage().contains("no Sentinel of redis.url says where the primary is"));
        }
    }

    @Test void aPasswordDoesNotFollowSentinelToAnotherMachineUnencrypted() {
        one.address = two.address = pair("203.0.113.7", "6379");
        try (Redis redis = redis(url(), "secret", "", 1000)) {
            String said = assertThrows(RedisException.class, redis::ready).getMessage();
            assertTrue(said.contains("203.0.113.7:6379") && said.contains("unencrypted") && !said.contains("secret"), said);
        }
        for (String url : List.of("redis-sentinel://sentinel.example.com/mymaster", "redis-sentinel://127.0.0.1,10.0.0.1/mymaster")) {
            var e = assertThrows(IllegalArgumentException.class, () -> redis(url, "secret", "", 1000));
            assertTrue(e.getMessage().contains("rediss-sentinel://"), e.getMessage());
            assertThrows(IllegalArgumentException.class, () -> redis(url, "", "secret", 1000));
        }
        redis("rediss-sentinel://sentinel.example.com/mymaster", "secret", "other", 1000).close();
    }

    /** The connections that wait open their own way: the rule is the same there. */
    @Test void norDoesOneThatWaitsTakeThePasswordThere() throws Exception {
        try (Redis redis = redis(url(), "secret", "", 1000)) {
            redis.ready();
            one.address = two.address = pair("203.0.113.7", "6379");
            old.close();
            await(() -> !redis.connected(), 1000);
            var waiting = redis.waiting();
            String said = assertThrows(RedisException.class, () -> waiting.call(Duration.ofSeconds(1), "BLPOP", "x", 1)).getMessage();
            assertTrue(said.contains("unencrypted") && !said.contains("secret"), said);
        }
    }

    @Test void addresses() {
        Target target = Target.of("redis-sentinel://me:p%40ss@a:1,[::1],b.example.com:26380/my.master-1/3", "", "", "s", "t");
        assertEquals("my.master-1", target.primary());
        assertEquals(List.of("a:1", "[::1]:26379", "b.example.com:26380"), target.sentinels().stream().map(Address::toString).toList());
        assertEquals("p@ss", target.server().password());
        assertEquals(3, target.server().database());
        assertEquals("t", target.sentinels().getFirst().password());
        assertTrue(Target.of("REDISS-SENTINEL://a/x", "", "", "", "").server().tls());
        for (String wrong : List.of("redis-sentinel://a", "redis-sentinel://a/", "redis-sentinel:///x", "redis-sentinel://a,/x", "redis-sentinel://a:0/x",
                "redis-sentinel://a:70000/x", "redis-sentinel://a b/x", "redis-sentinel://a/x/y", "redis-sentinel://a/x?db=1", "redis-sentinel://u:secret#1@a/x",
                "redis-sentinel://u:secret@b@a/x", "redis-sentinel://" + "h:1,h:2,h:3,h:4,h:5,h:6,h:7,h:8,h:9,h:10,h:11,h:12,h:13,h:14,h:15,h:16,h:17/x")) {
            var e = assertThrows(IllegalArgumentException.class, () -> Target.of(wrong, "", "", "", ""), wrong);
            assertTrue(!e.getMessage().contains("secret"), e.getMessage());
            assertNull(e.getCause());
        }
        assertThrows(IllegalArgumentException.class, () -> Target.of("redis://a", "", "", "", "pw"));
        assertThrows(IllegalArgumentException.class, () -> Target.of("redis-sentinel://a/x", "", "", "user", ""));
    }

    // ---------------------------------------------------------------- failing over

    @Test void aMessageOfSentinelIsFollowedAtOnce() throws Exception {
        try (Redis redis = redis()) {
            redis.ready();
            AtomicInteger moved = new AtomicInteger();
            redis.failedOver(moved::incrementAndGet);
            two.names(fresh, 2);
            two.says("+switch-master", "another 127.0.0.1 1 127.0.0.1 2");
            two.says("+switch-master", "mymaster 127.0.0.1 " + old.port() + " 127.0.0.1 " + fresh.port());
            await(() -> fresh.connections.get() == 1 && redis.connected(), 1000);
            redis.run("SET", "a", "b");
            assertTrue(got(fresh, "a") && !got(old, "a"));
            assertEquals(1, moved.get());
        }
    }

    @Test void aLostMessageIsNoticedLater() throws Exception {
        try (Redis redis = redis()) {
            redis.ready();
            one.names(fresh, 2);
            await(() -> fresh.connections.get() == 1, 8000);
            redis.run("SET", "a", "b");
            assertTrue(got(fresh, "a"));
        }
    }

    @Test void oneThatIsBehindDoesNotBringTheOldOneBack() throws Exception {
        try (Redis redis = redis()) {
            redis.ready();
            two.names(fresh, 2);
            two.says("+switch-master", "mymaster 127.0.0.1 " + old.port() + " 127.0.0.1 " + fresh.port());
            await(() -> fresh.connections.get() == 1 && redis.connected(), 1000);
            two.close();                                    // only the one that is behind is left
            one.says("+switch-master", "mymaster 127.0.0.1 " + fresh.port() + " 127.0.0.1 " + old.port());
            Thread.sleep(500);
            redis.run("SET", "a", "b");
            assertTrue(got(fresh, "a"));
            assertEquals(1, old.connections.get());
            assertEquals(1, fresh.connections.get());
        }
    }

    /** As after a failover that a Sentinel has not heard of: the old primary is a replica by now, and says so. */
    @Test void aReplicaThatIsNamedIsNotUsed() throws Exception {
        old.behave((command, out, socket) -> command.getFirst().equals("HELLO") ? FakeServer.HELLO.replace("$6\r\nmaster", "$7\r\nreplica") : null);
        try (Redis redis = redis()) {
            assertTrue(assertThrows(RedisException.class, redis::ready).getMessage().contains("the failover is not over"));
            var threads = Executors.newVirtualThreadPerTaskExecutor();
            try (threads) {
                Future<Object> waiting = threads.submit(() -> redis.run("SET", "a", "b"));
                Thread.sleep(300);
                one.names(fresh, 2);
                two.names(fresh, 2);
                assertEquals("OK", waiting.get(), "it waited for the new one");
            }
            assertTrue(got(fresh, "a") && !got(old, "a"));
        }
    }

    @Test void thePrimaryThatDiesIsReplaced() throws Exception {
        try (Redis redis = redis(url(), "", "", 1000)) {
            redis.ready();
            old.close();
            assertThrows(RedisException.class, () -> redis.run("GET", "x"));
            one.names(fresh, 2);
            one.says("+switch-master", "mymaster 127.0.0.1 " + old.port() + " 127.0.0.1 " + fresh.port());
            await(redis::connected, 1000);
            assertEquals("OK", redis.run("SET", "a", "b"));
            assertTrue(got(fresh, "a"));
        }
    }

    @Test void whoWaitsOnTheOldPrimaryIsToldAndGoesToTheNew() throws Exception {
        old.behave((command, out, socket) -> {
            if (command.getFirst().equals("BLPOP")) Thread.sleep(30_000);
            return null;
        });
        fresh.behave((command, out, socket) -> command.getFirst().equals("BLPOP") ? "+there\r\n" : null);
        try (Redis redis = redis(); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            redis.ready();
            var waiting = redis.waiting();
            Future<?> call = threads.submit(() -> assertThrows(RedisException.class, () -> waiting.call(Duration.ofSeconds(20), "BLPOP", "x", 20)));
            await(() -> got(old, "BLPOP"), 1000);
            two.names(fresh, 2);
            two.says("+switch-master", "mymaster 127.0.0.1 " + old.port() + " 127.0.0.1 " + fresh.port());
            long start = System.nanoTime();
            call.get();
            assertTrue(System.nanoTime() - start < 2_000_000_000L);
            assertEquals("there", waiting.call(Duration.ofSeconds(1), "BLPOP", "x", 1));
        }
    }

    /** Sentinel says where the new primary is before the failover is over: writes to the old one would be thrown away from then on. */
    @Test void theNewPrimaryIsUsedAsSoonAsItIsPromoted() throws Exception {
        try (Redis redis = redis()) {
            redis.ready();
            one.address = pair("127.0.0.1", String.valueOf(fresh.port()));
            one.answer = named("127.0.0.1", String.valueOf(old.port()), "2");       // as Sentinel does until the end
            one.says("+promoted-slave", "slave 127.0.0.1:" + fresh.port() + " 127.0.0.1 " + fresh.port() + " @ mymaster 127.0.0.1 " + old.port());
            await(() -> fresh.connections.get() == 1 && redis.connected(), 1000);
            redis.run("SET", "a", "b");
            assertTrue(got(fresh, "a"));
        }
    }

    /** A server that hangs says nothing to the one that is greeting it. */
    @Test void anAttemptOnAServerThatIsNotThePrimaryAnyMoreIsGivenUp() throws Exception {
        old.behave((command, out, socket) -> {
            if (command.getFirst().equals("HELLO")) Thread.sleep(30_000);
            return null;
        });
        try (Redis redis = redis(url(), "", "", 10_000); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Object> waiting = threads.submit(() -> redis.run("SET", "a", "b"));
            await(() -> got(old, "HELLO"), 2000);
            long start = System.nanoTime();
            two.names(fresh, 2);
            two.says("+switch-master", "mymaster 127.0.0.1 " + old.port() + " 127.0.0.1 " + fresh.port());
            assertEquals("OK", waiting.get());
            assertTrue(System.nanoTime() - start < 2_000_000_000L);
        }
    }

    private String leaving() { return "slave 127.0.0.1:" + fresh.port() + " 127.0.0.1 " + fresh.port() + " @ mymaster 127.0.0.1 " + old.port(); }

    /** What the old primary takes while a replica takes over is thrown away: nothing more goes to it. */
    @Test void commandsWaitWhileAReplicaTakesOver() throws Exception {
        try (Redis redis = redis(); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            redis.ready();
            one.says("+failover-state-send-slaveof-noone", leaving());
            Thread.sleep(100);
            Future<Object> waiting = threads.submit(() -> redis.run("SET", "a", "b"));
            Thread.sleep(300);
            assertTrue(!waiting.isDone() && !got(old, "a") && !got(fresh, "a"));
            two.names(fresh, 2);
            two.says("+switch-master", "mymaster 127.0.0.1 " + old.port() + " 127.0.0.1 " + fresh.port());
            assertEquals("OK", waiting.get());
            assertTrue(got(fresh, "a") && !got(old, "a"));
        }
    }

    @Test void theyGoOnIfNothingComesOfIt() throws Exception {
        try (Redis redis = redis()) {
            redis.ready();
            one.says("+failover-state-send-slaveof-noone", leaving());
            Thread.sleep(100);
            long start = System.nanoTime();
            assertEquals("OK", redis.run("SET", "a", "b"));
            long took = (System.nanoTime() - start) / 1_000_000;
            assertTrue(took > 1000 && took < 1900, took + " ms");
            assertTrue(got(old, "a"));
            start = System.nanoTime();
            redis.run("SET", "c", "d");
            assertTrue(System.nanoTime() - start < 500_000_000L);
        }
    }

    @Test void whatIsSaidAboutOthersHoldsNothingUp() throws Exception {
        try (Redis redis = redis()) {
            redis.ready();
            for (String about : List.of("slave x 127.0.0.1 1 @ another 127.0.0.1 " + old.port(), "slave x 127.0.0.1 1 @ mymaster 127.0.0.1 1",
                    "slave x 127.0.0.1 1 @ mymaster 127.0.0.1 x", "nonsense", "", "slave x 127.0.0.1 1 @ mymaster 127.0.0.1")) {
                one.says("+failover-state-send-slaveof-noone", about);
            }
            Thread.sleep(100);
            long start = System.nanoTime();
            redis.run("SET", "a", "b");
            assertTrue(System.nanoTime() - start < 500_000_000L);
        }
    }

    @Test void theSamePrimaryAgainIsNoFailover() throws Exception {
        try (Redis redis = redis()) {
            redis.ready();
            AtomicInteger moved = new AtomicInteger();
            redis.failedOver(moved::incrementAndGet);
            old.drop();
            await(() -> old.connections.get() == 2 && redis.connected(), 2000);
            one.says("+switch-master", "mymaster 127.0.0.1 1 127.0.0.1 " + old.port());
            Thread.sleep(300);
            assertEquals(2, old.connections.get());
            assertEquals(0, moved.get());
        }
    }

    @Test void aSentinelThatLetsNobodyBeToldIsStillAsked() throws Exception {
        one.subscribes = two.subscribes = false;
        try (Redis redis = redis()) {
            redis.ready();
            assertEquals("OK", redis.run("SET", "a", "b"));
            one.names(fresh, 2);
            await(() -> fresh.connections.get() == 1, 8000);
        }
    }

    @Test void nothingIsLeftRunning() throws Exception {
        Redis redis = redis();
        redis.ready();
        redis.close();
        await(() -> Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.getName().startsWith("summer-redis")), 3000);
        int asked = one.server.commands.size();
        Thread.sleep(200);
        assertEquals(asked, one.server.commands.size());
        assertThrows(RedisException.class, () -> redis.run("GET", "x"));
    }

    /** Failover upon failover while many threads write: all come through it, and nothing is sent twice. */
    @Test void manyThreadsThroughManyFailovers() throws Exception {
        var seen = new CopyOnWriteArrayList<String>();
        FakeServer.Behaviour counting = (command, out, socket) -> {
            if (command.getFirst().equals("SET")) seen.add(command.get(1));
            return null;
        };
        old.behave(counting);
        fresh.behave(counting);
        try (Redis redis = redis(); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            redis.ready();
            var running = new java.util.concurrent.atomic.AtomicBoolean(true);
            var sent = new AtomicInteger();
            var done = new AtomicInteger();
            List<Future<?>> all = new ArrayList<>();
            for (int t = 0; t < 40; t++) {
                int thread = t;
                all.add(threads.submit(() -> {
                    for (int i = 0; running.get(); i++) {
                        sent.incrementAndGet();
                        try {
                            redis.run("SET", thread + "-" + i, "x");
                            done.incrementAndGet();
                        } catch (RedisException broken) {
                            // on the way over
                        }
                    }
                }));
            }
            for (int epoch = 2; epoch < 8; epoch++) {
                FakeServer next = epoch % 2 == 0 ? fresh : old;
                int before = next.connections.get();
                one.names(next, epoch);
                two.names(next, epoch);
                one.says("+switch-master", "mymaster 127.0.0.1 1 127.0.0.1 " + next.port());
                await(() -> next.connections.get() > before && redis.connected(), 3000);
                Thread.sleep(100);
            }
            running.set(false);
            for (Future<?> each : all) each.get();
            assertEquals("OK", redis.run("SET", "last", "x"));
            assertEquals(seen.size(), new java.util.HashSet<>(seen).size(), "nothing twice");
            assertTrue(done.get() <= seen.size(), "nobody was told that it worked if it did not arrive");
            assertTrue(done.get() > sent.get() / 2, done + " of " + sent);
        }
    }
}
