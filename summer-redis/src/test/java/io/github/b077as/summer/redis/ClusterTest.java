package io.github.b077as.summer.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Servers of a Cluster that redirect, lie, hang or are gone, which real ones cannot be made to do on demand.  */
@Timeout(60)
class ClusterTest {
    private static final int THIRD = Keys.SLOTS / 3;

    /** As Redis writes it: texts, numbers, lists and maps. */
    private static String resp(Object value) {
        var out = new StringBuilder();
        switch (value) {
            case String s -> out.append('$').append(s.getBytes(StandardCharsets.UTF_8).length).append("\r\n").append(s).append("\r\n");
            case Integer n -> out.append(':').append(n).append("\r\n");
            case List<?> list -> {
                out.append('*').append(list.size()).append("\r\n");
                list.forEach(each -> out.append(resp(each)));
            }
            case Map<?, ?> map -> {
                out.append('%').append(map.size()).append("\r\n");
                map.forEach((k, v) -> out.append(resp(k)).append(resp(v)));
            }
            default -> throw new IllegalArgumentException(value.toString());
        }
        return out.toString();
    }

    private static List<Object> command(String name, int first) { return List.of(name, -1, List.of(), first, first, 1); }

    private static final String COMMANDS = resp(List.of(command("get", 1), command("set", 1), command("incr", 1), command("del", 1), command("mget", 1),
            command("multi", 0), command("exec", 0), command("ping", 0), command("keys", 0), command("scan", 0), command("dbsize", 0), command("publish", 0),
            List.of("eval", -3, List.of("movablekeys"), 0, 0, 0), List.of("xread", -4, List.of("movablekeys"), 0, 0, 0)));

    /** One server. {@code answers} says what is special about it; the rest it does as a server of a Cluster would. */
    private final class Node implements AutoCloseable {
        final Map<String, String> data = new ConcurrentHashMap<>();
        final List<Socket> asking = new CopyOnWriteArrayList<>();
        final FakeServer server;
        volatile FakeServer.Behaviour answers = (command, out, socket) -> null;
        volatile String mode = "cluster";

        Node() throws IOException {
            server = new FakeServer((command, out, socket) -> {
                String special = answers.answer(command, out, socket);
                if (special != null) return special;
                return switch (command.getFirst()) {
                    case "HELLO" -> resp(Map.of("server", "redis", "version", "8.12.2", "mode", mode, "role", "master"));
                    case "CLUSTER" -> command.get(1).equals("INFO") ? resp("cluster_state:ok\r\ncluster_current_epoch:" + epoch + "\r\n") : shards();
                    case "COMMAND" -> COMMANDS;
                    case "GET" -> data.containsKey(command.get(1)) ? resp(data.get(command.get(1))) : "_\r\n";
                    case "SET" -> {
                        data.put(command.get(1), command.get(2));
                        yield "+OK\r\n";
                    }
                    case "PING" -> "+PONG\r\n";
                    default -> "+OK\r\n";
                };
            });
        }

        int port() { return server.port(); }

        String at() { return "127.0.0.1:" + port(); }

        /** How many commands of this name it was sent. */
        long sent(String name) { return server.commands.stream().filter(c -> c.getFirst().equals(name)).count(); }

        @Override public void close() throws IOException { server.close(); }
    }

    private record Shard(int from, int to, Node primary, List<Node> replicas) { }

    private Node one, two, three;
    private volatile List<Shard> map;
    private volatile long epoch = 1;
    /** Instead of what the map says, when a test lies. */
    private volatile String lie;
    private final List<Node> extra = new ArrayList<>();

    @BeforeEach void start() throws IOException {
        one = new Node();
        two = new Node();
        three = new Node();
        map = List.of(new Shard(0, THIRD - 1, one, List.of()), new Shard(THIRD, 2 * THIRD - 1, two, List.of()), new Shard(2 * THIRD, Keys.SLOTS - 1, three, List.of()));
    }

    @AfterEach void stop() throws IOException {
        one.close();
        two.close();
        three.close();
        for (Node node : extra) node.close();
    }

    private Node node() throws IOException {
        Node node = new Node();
        extra.add(node);
        return node;
    }

    private static Map<String, Object> described(Node node, String role) {
        return Map.of("port", node.port(), "ip", "127.0.0.1", "endpoint", "127.0.0.1", "role", role, "health", "online");
    }

    private String shards() {
        if (lie != null) return lie;
        List<Object> out = new ArrayList<>();
        for (Shard shard : map) {
            List<Object> nodes = new ArrayList<>(List.of(described(shard.primary, "master")));
            shard.replicas.forEach(replica -> nodes.add(described(replica, "replica")));
            out.add(Map.of("slots", List.of(shard.from, shard.to), "nodes", nodes));
        }
        return resp(out);
    }

    private String url() { return "redis-cluster://" + one.at() + "," + two.at(); }

    private static Redis redis(String url, String password, long millis) {
        return new Redis(url, "", password, Duration.ofMillis(millis), "", "1MB", "", false, "", "");
    }

    private Redis redis() { return redis(url(), "", 2000); }

    /** A key whose slot is in the given third of them. */
    private static String key(int third) {
        for (int i = 0; ; i++) if (Math.min(2, Keys.slot(("k" + i).getBytes(StandardCharsets.UTF_8)) / THIRD) == third) return "k" + i;
    }

    private static int slot(String key) { return Keys.slot(key.getBytes(StandardCharsets.UTF_8)); }

    private static String moved(String key, Node to) { return "-MOVED " + slot(key) + " " + to.at() + "\r\n"; }

    /** Answers {@code name} with what is given, and everything else as usual. */
    private static FakeServer.Behaviour on(String name, String answer) { return (command, out, socket) -> command.getFirst().equals(name) ? answer : null; }

    private static void await(BooleanSupplier done, long millis) throws InterruptedException {
        long until = System.nanoTime() + millis * 1_000_000;
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "not within " + millis + " ms");
            Thread.sleep(5);
        }
    }

    private static int slotOf(String key) { return slot(key); }

    @Test void slotsAsRedisCountsThem() {
        assertEquals(12739, slotOf("123456789"));
        assertEquals(slotOf("user1000"), slotOf("{user1000}.following"));
        assertEquals(slotOf("user1000"), slotOf("x{user1000}.followers"));
        assertEquals(slotOf("{bar"), slotOf("foo{{bar}}zap"));
        assertEquals(slotOf("bar"), slotOf("foo{bar}{zap}"));
        assertEquals(8363, slotOf("foo{}{bar}"), "empty braces count for nothing, the whole of it does");
        assertTrue(slotOf("{a") >= 0 && slotOf("}a{") >= 0 && slotOf("") == 0);
    }

    @Test void eachKeyGoesToItsServer() {
        try (Redis redis = redis()) {
            redis.ready();
            for (int i = 0; i < 3; i++) redis.run("SET", key(i), "v" + i);
            assertEquals("v0", one.data.get(key(0)));
            assertEquals("v1", two.data.get(key(1)));
            assertEquals("v2", three.data.get(key(2)));
            assertEquals("v2", redis.run("GET", key(2)));
            assertEquals(List.of("v2", "v0", "v1"), redis.together(List.of(new Object[] {"GET", key(2)}, new Object[] {"GET", key(0)}, new Object[] {"GET", key(1)})),
                    "several servers, one order");
        }
    }

    @Test void movedIsFollowedAndRemembered() {
        String key = key(0);
        one.answers = on("GET", moved(key, two));
        two.data.put(key, "there");
        try (Redis redis = redis()) {
            redis.ready();
            assertEquals("there", redis.run("GET", key));
            assertEquals("there", redis.run("GET", key));
            assertEquals(1, one.sent("GET"), "asked once, then known");
        }
    }

    @Test void askIsForThatOneCommand() {
        String key = key(0);
        one.answers = on("GET", "-ASK " + slot(key) + " " + two.at() + "\r\n");
        two.data.put(key, "moving");
        try (Redis redis = redis()) {
            redis.ready();
            assertEquals("moving", redis.run("GET", key));
            assertEquals("moving", redis.run("GET", key));
            assertEquals(2, one.sent("GET"), "the slot is still the first server's");
            assertEquals(2, two.sent("ASKING"));
            int asking = two.server.commands.indexOf(List.of("ASKING"));
            assertEquals(List.of("GET", key), two.server.commands.get(asking + 1));
        }
    }

    @Test void aLoopOfRedirectsEnds() {
        String key = key(0);
        one.answers = on("GET", moved(key, two));
        two.answers = on("GET", moved(key, one));
        try (Redis redis = redis()) {
            redis.ready();
            var e = assertThrows(RedisException.class, () -> redis.run("GET", key));
            assertTrue(e.getMessage().contains("MOVED"), e.getMessage());
            assertEquals(6, one.sent("GET") + two.sent("GET"), "one, and five redirects");
        }
    }

    /** Whoever can answer for one server must not get the password sent wherever it likes. */
    @Test void aRedirectToAStrangerIsRefused() throws IOException {
        Node stranger = node();
        String key = key(0);
        one.answers = on("GET", moved(key, stranger));
        try (Redis redis = redis()) {
            redis.ready();
            var e = assertThrows(RedisException.class, () -> redis.run("GET", key));
            assertTrue(e.getMessage().contains("not a server of the Cluster"), e.getMessage());
            assertEquals(0, stranger.server.connections.get());
        }
    }

    /** While a slot moves, a block is sent there and asked to wait, again and again: that is no loop. */
    @Test void aMoveThatTakesAWhileIsNotALoop() {
        String key = key(0);
        var times = new AtomicInteger();
        one.answers = on("GET", "-ASK " + slot(key) + " " + two.at() + "\r\n");
        two.answers = (command, out, socket) -> command.getFirst().equals("GET") && times.incrementAndGet() < 12 ? "-TRYAGAIN Multiple keys request during rehashing of slot\r\n" : null;
        two.data.put(key, "arrived");
        try (Redis redis = redis()) {
            redis.ready();
            assertEquals("arrived", redis.run("GET", key));
            assertEquals(12, times.get());
        }
    }

    @Test void whatIsNotDoneNowIsAskedAgain() {
        String key = key(0);
        for (String why : List.of("TRYAGAIN Multiple keys request during rehashing", "CLUSTERDOWN The cluster is down", "LOADING Redis is loading")) {
            var times = new AtomicInteger();
            one.answers = (command, out, socket) -> command.getFirst().equals("GET") && times.incrementAndGet() < 4 ? "-" + why + "\r\n" : null;
            one.data.put(key, why);
            try (Redis redis = redis()) {
                redis.ready();
                assertEquals(why, redis.run("GET", key));
                assertEquals(4, times.get());
            }
        }
        one.answers = on("GET", "-CLUSTERDOWN The cluster is down\r\n");
        try (Redis redis = redis(url(), "", 300)) {
            redis.ready();
            long start = System.nanoTime();
            var e = assertThrows(RedisException.class, () -> redis.run("GET", key));
            assertTrue(e.getMessage().contains("CLUSTERDOWN"), e.getMessage());
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertTrue(millis >= 100 && millis < 1000, millis + " ms");
        }
    }

    @Test void whatIsRefusedForAnotherReasonIsNotSentAgain() {
        String key = key(0);
        one.answers = on("INCR", "-ERR value is not an integer or out of range\r\n");
        try (Redis redis = redis()) {
            redis.ready();
            assertThrows(RedisException.class, () -> redis.run("INCR", key));
            assertEquals(1, one.sent("INCR"));
        }
    }

    @Test void aMapThatIsWrongInOnePlaceIsRefused() {
        Map<String, Object> node = described(one, "master");
        record Case(Object shards, String said) { }
        for (Case c : List.of(
                new Case(List.of(Map.of("slots", List.of(0, 100), "nodes", List.of(node)), Map.of("slots", List.of(100, 200), "nodes", List.of(node))), "two servers"),
                new Case(List.of(Map.of("slots", List.of(0, 16384), "nodes", List.of(node))), "there are not"),
                new Case(List.of(Map.of("slots", List.of(5, 4), "nodes", List.of(node))), "there are not"),
                new Case(List.of(Map.of("slots", List.of(1), "nodes", List.of(node))), "cannot be read"),
                new Case(List.of(Map.of("slots", List.of(), "nodes", List.of(node))), "no slots"),
                new Case(List.of(Map.of("slots", List.of(0, 1), "nodes", List.of(Map.of("port", 6379, "endpoint", "a b", "role", "master")))), "no address"),
                new Case(List.of(Map.of("slots", List.of(0, 1), "nodes", List.of(Map.of("port", 70000, "endpoint", "127.0.0.1", "role", "master")))), "no address"),
                new Case(List.of(Map.of("slots", List.of(0, 1), "nodes", List.of(Map.of("endpoint", "127.0.0.1", "role", "master")))), "without a port"),
                new Case(List.of(Map.of("slots", List.of(0, 1), "nodes", java.util.Collections.nCopies(1001, node))), "more than 1000"),
                new Case("nonsense", "what its map is"))) {
            lie = resp(c.shards);
            try (Redis redis = redis()) {
                var e = assertThrows(RedisException.class, redis::ready, c.said);
                assertTrue(e.getMessage().contains(c.said), c.said + ": " + e.getMessage());
            }
        }
    }

    @Test void theNamedServersObeyThePasswordRule() {
        lie = resp(List.of(Map.of("slots", List.of(0, 16383), "nodes", List.of(Map.of("port", 6379, "endpoint", "192.0.2.7", "role", "master")))));
        try (Redis redis = redis(url(), "secret", 500)) {
            var e = assertThrows(RedisException.class, redis::ready);
            assertTrue(e.getMessage().contains("192.0.2.7:6379") && e.getMessage().contains("unencrypted"), e.getMessage());
        }
        var e = assertThrows(IllegalArgumentException.class, () -> redis("redis-cluster://192.0.2.7", "secret", 500));
        assertTrue(e.getMessage().contains("rediss-cluster://"), e.getMessage());
    }

    @Test void theUrlAndTheServerHaveToFit() {
        one.mode = two.mode = "standalone";
        try (Redis redis = redis()) {
            assertTrue(assertThrows(RedisException.class, redis::ready).getMessage().contains("not part of a Redis Cluster"));
        }
        three.mode = "cluster";
        try (Redis redis = redis("redis://" + three.at(), "", 2000)) {
            assertTrue(assertThrows(RedisException.class, redis::ready).getMessage().contains("redis-cluster://"));
        }
    }

    @Test void theUrlItself() {
        Target target = Target.of("rediss-cluster://ann:p%40ss@a:7000,[::1],c:7002/", "", "", "", "");
        assertEquals(List.of("a:7000", "[::1]:6379", "c:7002"), target.cluster().stream().map(Address::toString).toList());
        assertEquals("p@ss", target.server().password());
        assertTrue(target.server().tls() && target.clustered() && !target.sentinel());
        for (String wrong : List.of("redis-cluster://", "redis-cluster://a/0", "redis-cluster://a,,b", "redis-cluster://a:0", "redis-cluster://a?x=1",
                "redis-cluster://" + "a,b,".repeat(1) + String.join(",", java.util.stream.IntStream.range(0, 33).mapToObj(i -> "h" + i).toList()))) {
            var e = assertThrows(IllegalArgumentException.class, () -> Target.of(wrong, "", "secret", "", ""), wrong);
            assertTrue(!e.getMessage().contains("secret"));
        }
        assertThrows(IllegalArgumentException.class, () -> Target.of("redis-cluster://a", "", "", "", "sentinel-password"));
        assertThrows(IllegalArgumentException.class, () -> new Redis("redis-cluster://localhost", "", "", Duration.ofSeconds(1), "{app}:", "1MB", "", false, "", ""));
    }

    @Test void whatOnlyOneServerWouldGetIsRefused() {
        try (Redis redis = redis()) {
            redis.ready();
            for (Object[] command : List.of(new Object[] {"KEYS", "*"}, new Object[] {"SCAN", 0}, new Object[] {"DBSIZE"}, new Object[] {"EVAL", "return 1", 0})) {
                var e = assertThrows(IllegalArgumentException.class, () -> redis.run(command));
                assertTrue(e.getMessage().contains("Cluster"), e.getMessage());
                assertThrows(IllegalArgumentException.class, () -> redis.atomic(all -> all.run(command)));
            }
            assertEquals(0, one.sent("KEYS") + two.sent("KEYS") + three.sent("KEYS"));
            redis.run("PING");
            redis.run("PUBLISH", "news", "x");
            redis.run("EVAL", "return 1", 1, key(1));
            assertEquals(1, two.sent("EVAL"));
        }
    }

    @Test void atomicNeedsOneSlot() {
        try (Redis redis = redis()) {
            redis.ready();
            var e = assertThrows(IllegalArgumentException.class, () -> redis.atomic(all -> {
                all.run("SET", "a", 1);
                all.run("SET", "b", 1);
            }));
            assertTrue(e.getMessage().contains("braces"), e.getMessage());
            assertEquals(0, one.sent("MULTI") + two.sent("MULTI") + three.sent("MULTI"));
        }
    }

    /** What a server does with a block when the first command of it is elsewhere: nothing of it. */
    private static FakeServer.Behaviour aborts(String redirect) {
        return (command, out, socket) -> switch (command.getFirst()) {
            case "SET", "INCR" -> redirect;
            case "EXEC" -> "-EXECABORT Transaction discarded because of previous errors.\r\n";
            default -> null;
        };
    }

    @Test void aBlockGoesAsAWholeWhereItsKeyIs() {
        String key = key(0);
        one.answers = aborts(moved(key, two));
        two.answers = (command, out, socket) -> command.getFirst().equals("EXEC") ? "*2\r\n+OK\r\n:1\r\n" : null;
        try (Redis redis = redis()) {
            redis.ready();
            assertEquals(List.of("OK", 1L), redis.atomic(all -> {
                all.run("SET", key, 0);
                all.run("INCR", key);
            }));
            assertEquals(1, two.sent("MULTI"));
            assertEquals(1, two.sent("EXEC"));
        }
    }

    @Test void aNewMapIsAskedForAndAnOldOneIgnored() throws Exception {
        Node spare = node();
        String key = key(0);
        var heard = new AtomicInteger();
        try (Redis redis = redis(url(), "", 500)) {
            redis.failedOver(heard::incrementAndGet);
            redis.ready();
            redis.run("SET", key, "a");
            // the first server is gone, and another has its slots
            one.close();
            map = List.of(new Shard(0, THIRD - 1, spare, List.of()), map.get(1), map.get(2));
            epoch = 2;
            spare.data.put(key, "b");
            await(() -> spare.server.connections.get() > 0 && heard.get() == 1, 8000);
            assertEquals("b", redis.run("GET", key));
            // somebody who is behind says it as it was
            map = List.of(new Shard(0, THIRD - 1, two, List.of()), map.get(1), map.get(2));
            epoch = 1;
            redis.run("SET", key(1), "x");
            Thread.sleep(700);
            assertEquals("b", redis.run("GET", key));
            assertEquals(1, heard.get());
        }
    }

    /** Before the map says that a replica took over, the old primary does. */
    @Test void aReplicaThatTookOverIsBelievedAtOnce() throws Exception {
        Node replica = node();
        map = List.of(new Shard(0, THIRD - 1, one, List.of(replica)), map.get(1), map.get(2));
        String key = key(0);
        var heard = new AtomicInteger();
        replica.data.put(key, "promoted");
        try (Redis redis = redis()) {
            redis.failedOver(heard::incrementAndGet);
            redis.ready();
            one.answers = on("GET", moved(key, replica));
            assertEquals("promoted", redis.run("GET", key));
            assertEquals(1, heard.get(), "before anything went to it");
        }
    }

    /** A slot that moves between two primaries loses nothing, so nothing is forgotten as after a failover. */
    @Test void aSlotThatMovesIsNoFailover() throws Exception {
        String key = key(0);
        var heard = new AtomicInteger();
        try (Redis redis = redis()) {
            redis.failedOver(heard::incrementAndGet);
            redis.ready();
            one.answers = on("GET", moved(key, two));
            redis.run("GET", key);
            assertEquals(0, heard.get());
        }
    }

    @Test void changesAreToldByEveryPrimaryAndAWaitingCommandGoesByItsKey() throws Exception {
        try (Redis redis = redis()) {
            redis.ready();
            redis.follow("cache:", keys -> { }, () -> { });
            await(() -> one.sent("CLIENT") == 1 && two.sent("CLIENT") == 1 && three.sent("CLIENT") == 1, 3000);
            try (var own = redis.waiting()) {
                String stream = key(1);
                two.answers = on("XREAD", "_\r\n");
                own.call(Duration.ofMillis(100), "XREAD", "BLOCK", 100, "STREAMS", stream, "0");
                assertEquals(1, two.sent("XREAD"));
                two.answers = on("XREAD", moved(stream, three));
                three.answers = on("XREAD", "_\r\n");
                own.call(Duration.ofMillis(100), "XREAD", "BLOCK", 100, "STREAMS", stream, "0");
                assertEquals(1, three.sent("XREAD"));
            }
        }
    }

    /** The address in redis.url is a replica, say: what it reports is what its primary reports, and its own writes with it. */
    @Test void onlyPrimariesAreListenedTo() throws Exception {
        Node spare = node();
        map = List.of(new Shard(0, THIRD - 1, spare, List.of(one)), map.get(1), map.get(2));
        var tracked = new ConcurrentHashMap<Node, Socket>();
        for (Node node : List.of(one, two)) {
            node.answers = (command, out, socket) -> {
                if (command.getFirst().equals("CLIENT")) tracked.put(node, socket);
                return null;
            };
        }
        var heard = new CopyOnWriteArrayList<String>();
        try (Redis redis = redis()) {
            redis.follow("cache:", heard::addAll, () -> { });
            redis.ready();
            await(() -> tracked.containsKey(two), 3000);
            assertEquals(1, two.server.connections.get(), "one connection to a primary");
            for (Node node : List.of(one, two)) {
                Socket socket = tracked.get(node);
                if (socket == null || socket.isClosed()) continue;
                socket.getOutputStream().write((">2\r\n" + resp("invalidate") + resp(List.of("cache:" + (node == one ? "replica" : "primary"))))
                        .getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
            }
            await(() -> heard.contains("cache:primary"), 1000);
            Thread.sleep(100);
            assertEquals(List.of("cache:primary"), heard);
        }
    }

    /** It is gone, another takes its slots, and it is back before its link was closed. */
    @Test void aServerThatComesBackSoonIsConnectedToAgain() throws Exception {
        Node spare = node();
        String key = key(0);
        var down = new AtomicBoolean();
        var back = new AtomicBoolean();
        one.answers = (command, out, socket) -> down.get() && command.getFirst().equals("HELLO") ? "-ERR not yet\r\n" : null;
        spare.answers = (command, out, socket) -> back.get() && command.getFirst().equals("GET") ? moved(key, one) : null;
        spare.data.put(key, "spare");
        one.data.put(key, "one");
        try (Redis redis = redis(url(), "", 5000)) {
            redis.ready();
            assertEquals("one", redis.run("GET", key));
            down.set(true);
            map = List.of(new Shard(0, THIRD - 1, spare, List.of()), map.get(1), map.get(2));
            epoch = 2;
            for (Socket socket : one.server.sockets) socket.close();
            await(() -> spare.sent("HELLO") == 1, 8000);
            Thread.sleep(300);      // the thread that connected to the first one has seen that it is retired
            map = List.of(new Shard(0, THIRD - 1, one, List.of()), map.get(1), map.get(2));
            epoch = 3;
            down.set(false);
            back.set(true);
            assertEquals("one", redis.run("GET", key));
        }
    }

    /** Whoever had a slot may not have reported its last changes. */
    @Test void aSlotThatMovedForgetsTheCopies() throws Exception {
        String key = key(0);
        var forgot = new AtomicInteger();
        try (Redis redis = redis()) {
            redis.follow("cache:", keys -> { }, forgot::incrementAndGet);
            redis.ready();
            Thread.sleep(300);
            int before = forgot.get();
            one.answers = on("GET", moved(key, two));
            map = List.of(new Shard(0, slot(key) - 1, one, List.of()), new Shard(slot(key), slot(key), two, List.of()),
                    new Shard(slot(key) + 1, THIRD - 1, one, List.of()), map.get(1), map.get(2));
            redis.run("GET", key);
            await(() -> forgot.get() > before, 3000);
        }
    }

    @Test void nothingIsLeftRunning() throws Exception {
        Redis redis = redis();
        redis.ready();
        redis.close();
        await(() -> Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.getName().startsWith("summer-redis")), 3000);
        long asked = one.server.commands.size();
        Thread.sleep(200);
        assertEquals(asked, one.server.commands.size());
        assertThrows(RedisException.class, () -> redis.run("GET", "x"));
    }

    @Test void oneServerThatIsGoneDoesNotStopTheStartOrTheOthers() throws Exception {
        three.close();
        try (Redis redis = redis(url(), "", 300)) {
            redis.ready();
            redis.run("SET", key(0), "v");
            assertEquals("v", redis.run("GET", key(0)));
            assertTrue(assertThrows(RedisException.class, () -> redis.run("GET", key(2))).getMessage().contains(three.at()));
            assertThrows(RedisException.class, redis::check);
        }
    }

    @Test void theUrlNamesMoreThanOneInCaseTheFirstIsGone() throws Exception {
        String url = url();
        one.close();
        map = List.of(new Shard(0, THIRD - 1, two, List.of()), map.get(1), map.get(2));
        try (Redis redis = redis(url, "", 500)) {
            redis.ready();
            redis.run("SET", key(0), "v");
            assertEquals("v", two.data.get(key(0)));
        }
    }
}
