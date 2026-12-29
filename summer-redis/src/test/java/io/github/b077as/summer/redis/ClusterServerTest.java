package io.github.b077as.summer.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A real Cluster: {@code -Dsummer.test.cluster=redis-cluster://127.0.0.1:7001,127.0.0.1:7002,127.0.0.1:7003}, set up by
 * {@code .github/redis/cluster.sh}. Primaries are switched, shut down and made to hang, and slots are moved while threads write.
 */
@Timeout(180)
@EnabledIfSystemProperty(named = "summer.test.cluster", matches = ".+")
class ClusterServerTest {
    private final String url = System.getProperty("summer.test.cluster");
    private final Target target = Target.of(url, "", System.getProperty("summer.test.redis.password", ""), "", "");
    private Redis redis;

    @BeforeEach void connect() throws Exception {
        settled();
        redis = open();
        redis.ready();
        redis.scan("cluster:*", keys -> keys.forEach(key -> redis.run("DEL", key)));
    }

    @AfterEach void close() {
        redis.close();
    }

    private Redis open() {
        return new Redis(url, "", target.server().password(), Duration.ofSeconds(2), "cluster:", "1MB", System.getProperty("summer.test.redis.trust", ""), false, "", "");
    }

    // ---------------------------------------------------------------- the test's own hand on the servers

    /** One command on a connection of its own. */
    private Object send(Address to, Object... command) throws IOException {
        try (Socket socket = socket(to)) {
            var in = new Answers(socket.getInputStream(), 1 << 22);
            if (!to.password().isEmpty()) {
                socket.getOutputStream().write(Command.encode(1 << 20, "AUTH", to.password()));
                Answers.text(in.next());
            }
            socket.getOutputStream().write(Command.encode(1 << 20, command));
            return Answers.text(in.next());
        }
    }

    private static Socket socket(Address to) throws IOException {
        Socket tcp = new Socket();
        tcp.connect(new InetSocketAddress(to.host(), to.port()), 2000);
        tcp.setSoTimeout(5000);
        return to.tls() ? Redis.sockets(System.getProperty("summer.test.redis.trust", "")).createSocket(tcp, to.host(), to.port(), true) : tcp;
    }

    private record Node(String id, Address at, boolean primary, String primaryId, int from, int to) {
        boolean has(int slot) { return primary && slot >= from && slot <= to; }
    }

    /** As the first server that answers sees it. */
    private List<Node> nodes() throws IOException {
        IOException failed = null;
        for (int port = 7001; port <= 7006; port++) {
            String text;
            try {
                text = (String) send(target.server().at("127.0.0.1", port), "CLUSTER", "NODES");
            } catch (IOException e) {
                failed = e;
                continue;
            }
            List<Node> out = new ArrayList<>();
            for (String line : text.split("\n")) {
                String[] part = line.strip().split(" ");
                if (part.length < 8 || part[2].contains("fail") || part[2].contains("handshake")) continue;
                int at = Integer.parseInt(part[1].substring(part[1].indexOf(':') + 1, part[1].indexOf('@')));
                int from = -1, to = -2;
                // the widest range: a slot moved for a test can make a second, small one
                for (int i = 8; i < part.length; i++) {
                    if (part[i].startsWith("[")) continue;
                    String[] range = part[i].split("-");
                    int low = Integer.parseInt(range[0]), high = Integer.parseInt(range[range.length - 1]);
                    if (high - low > to - from) {
                        from = low;
                        to = high;
                    }
                }
                out.add(new Node(part[0], target.server().at("127.0.0.1", at), part[2].contains("master"), part[3], from, to));
            }
            return out;
        }
        throw failed;
    }

    private Node primaryOf(int slot) throws IOException {
        String slots = null;
        for (int port = 7001; port <= 7006 && slots == null; port++) {
            try {
                for (Object each : (List<?>) send(target.server().at("127.0.0.1", port), "CLUSTER", "SLOTS")) {
                    List<?> range = (List<?>) each;
                    if (slot < (Long) range.get(0) || slot > (Long) range.get(1)) continue;
                    List<?> primary = (List<?>) range.get(2);
                    String id = (String) primary.get(2);
                    return nodes().stream().filter(n -> n.id.equals(id)).findFirst().orElse(null);
                }
                slots = "";
            } catch (IOException e) {
                // it is down
            }
        }
        return null;
    }

    private Node replicaOf(Node primary) throws IOException { return nodes().stream().filter(n -> !n.primary && n.primaryId.equals(primary.id)).findFirst().orElseThrow(); }

    /** Three primaries with slots, each with a replica that follows it, and all six agree that all is well. */
    private void settled() throws Exception {
        long until = System.nanoTime() + 90_000_000_000L;
        while (true) {
            try {
                var nodes = nodes();
                int good = 0;
                for (int port = 7001; port <= 7006; port++) {
                    Address at = target.server().at("127.0.0.1", port);
                    String info = (String) send(at, "CLUSTER", "INFO");
                    String replication = (String) send(at, "INFO", "replication");
                    if (info.contains("cluster_state:ok") && info.contains("cluster_slots_ok:16384") && info.contains("cluster_known_nodes:6")
                            && (replication.contains("master_link_status:up") || replication.contains("role:master") && replication.contains("connected_slaves:1"))) good++;
                }
                long primaries = nodes.stream().filter(n -> n.primary && n.from >= 0).count();
                if (good == 6 && primaries == 3) return;
            } catch (IOException | RedisException e) {
                // one of them is coming back
            }
            assertTrue(System.nanoTime() < until, "the Cluster did not settle");
            Thread.sleep(200);
        }
    }

    private static void await(BooleanSupplier done, long millis) throws InterruptedException {
        long until = System.nanoTime() + millis * 1_000_000;
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "not within " + millis + " ms");
            Thread.sleep(10);
        }
    }

    /** A tag whose slot is on the same server as that slot. */
    private static String tagIn(Node node) {
        for (int i = 0; ; i++) if (node.has(Keys.slot(("t" + i).getBytes(StandardCharsets.UTF_8)))) return "t" + i;
    }

    private static int slot(String tag) { return Keys.slot(tag.getBytes(StandardCharsets.UTF_8)); }

    // ---------------------------------------------------------------- what the writers do

    private interface Trouble {
        /** @return when the Cluster had made the change, in nanoseconds */
        long run() throws Exception;
    }

    private record Outcome(long written, long failed, long lost, long stopOfTheTroubled, long stopOfTheOthers, long late) { }

    /**
     * 40 threads write, half of them to keys of {@code troubled} and half to keys elsewhere, while {@code trouble} happens. Every
     * fourth write is a block of two keys. No write may be there twice. What a primary took and did not pass on before it was
     * replaced is lost: that is how Redis replicates, and the number is printed.
     */
    private Outcome through(String what, String troubled, String elsewhere, Trouble trouble) throws Exception {
        var running = new AtomicBoolean(true);
        var acknowledged = new ConcurrentHashMap<String, List<String>>();
        var sent = new AtomicInteger();
        var failed = new AtomicInteger();
        var last = new AtomicLong[] {new AtomicLong(), new AtomicLong()};
        var stop = new AtomicLong[] {new AtomicLong(), new AtomicLong()};
        var began = new AtomicLong(Long.MAX_VALUE);
        var switched = new AtomicLong(Long.MAX_VALUE);
        var late = new AtomicLong();
        long changed;
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> all = new ArrayList<>();
            for (int t = 0; t < 40; t++) {
                int thread = t, side = t % 2;
                String tag = side == 0 ? troubled : elsewhere;
                // several keys of one slot: while it moves, some are on one server and some on the other
                String list = redis.key("written:{" + tag + "}:" + thread / 2);
                String second = redis.key("also:{" + tag + "}:" + thread / 2);
                all.add(threads.submit(() -> {
                    for (int i = 0; running.get(); i++) {
                        String id = thread + "-" + i;
                        sent.incrementAndGet();
                        try {
                            if (i % 4 == 3) {
                                redis.atomic(block -> {
                                    block.run("RPUSH", list, id);
                                    block.run("RPUSH", second, id);
                                });
                            } else {
                                redis.run("RPUSH", list, id);
                            }
                            acknowledged.computeIfAbsent(list, k -> new CopyOnWriteArrayList<>()).add(id);
                            long now = System.nanoTime();
                            long before = last[side].getAndSet(now);
                            if (before != 0 && now > began.get()) stop[side].accumulateAndGet(now - before, Math::max);
                            if (side == 0 && now > switched.get()) late.accumulateAndGet(now - Math.max(before, switched.get()), Math::max);
                        } catch (RedisException broken) {
                            failed.incrementAndGet();
                        }
                        Thread.sleep(2);
                    }
                    return null;
                }));
            }
            try {
                Thread.sleep(500);
                began.set(System.nanoTime());
                changed = trouble.run();
                switched.set(changed);
                settled();
                Thread.sleep(1000);
            } finally {
                // or a test that fails waits for its writers until it times out
                running.set(false);
            }
            for (Future<?> each : all) each.get();
        }
        long written = 0, lost = 0;
        for (var each : acknowledged.entrySet()) {
            List<?> stored = (List<?>) redis.run("LRANGE", each.getKey(), 0, -1);
            var unique = new HashSet<Object>(stored);
            assertEquals(stored.size(), unique.size(), "written twice: " + each.getKey());
            written += each.getValue().size();
            lost += each.getValue().stream().filter(id -> !unique.contains(id)).count();
        }
        var outcome = new Outcome(written, failed.get(), lost, stop[0].get() / 1_000_000, stop[1].get() / 1_000_000, late.get() / 1_000_000);
        System.out.printf("%s: longest stop %d ms on the server concerned (%d ms after the Cluster had changed), %d ms on the others; %d written, %d failed, %d lost in replication%n",
                what, outcome.stopOfTheTroubled, outcome.late, outcome.stopOfTheOthers, written, failed.get(), lost);
        assertTrue(written > 0 && written + failed.get() <= sent.get());
        String after = redis.key("after:{" + troubled + "}");
        assertEquals("OK", redis.run("SET", after, "x"));
        assertEquals("x", send(primaryOf(slot(troubled)).at, "GET", after));
        return outcome;
    }

    /** Waits until another server than {@code before} has the slot. */
    private long replaced(Node before, int slot) throws Exception {
        long until = System.nanoTime() + 60_000_000_000L;
        while (true) {
            Node now = primaryOf(slot);
            if (now != null && !now.id.equals(before.id)) return System.nanoTime();
            assertTrue(System.nanoTime() < until, "no failover");
            Thread.sleep(10);
        }
    }

    private List<Node> primaries() throws IOException { return nodes().stream().filter(n -> n.primary && n.from >= 0).toList(); }

    @Test void aFailoverThatIsAskedFor() throws Exception {
        var primaries = primaries();
        Node old = primaries.getFirst();
        String tag = tagIn(old);
        Outcome outcome = through("asked", tag, tagIn(primaries.get(1)), () -> {
            send(replicaOf(old).at, "CLUSTER", "FAILOVER");
            return replaced(old, slot(tag));
        });
        assertEquals(0, outcome.lost);
        assertEquals(0, outcome.failed);
        assertTrue(outcome.late < 1000, "the client was late");
    }

    @Test void aPrimaryThatDies() throws Exception {
        var primaries = primaries();
        Node old = primaries.getFirst();
        String tag = tagIn(old);
        Outcome outcome = through("died", tag, tagIn(primaries.get(1)), () -> {
            try {
                send(old.at, "SHUTDOWN", "NOSAVE");
            } catch (IOException closedAsAsked) {
                // it does not answer this one
            }
            return replaced(old, slot(tag));
        });
        assertTrue(outcome.late < 1500, "the client was late: " + outcome.late);
        assertTrue(outcome.stopOfTheOthers < 2000, "the other servers were held up: " + outcome.stopOfTheOthers);
    }

    /** It keeps its connections and says nothing. */
    @Test void aPrimaryThatHangs() throws Exception {
        var primaries = primaries();
        Node old = primaries.getFirst();
        String tag = tagIn(old);
        Outcome outcome = through("hung", tag, tagIn(primaries.get(1)), () -> {
            Socket sleeping = socket(old.at);
            var out = sleeping.getOutputStream();
            if (!old.at.password().isEmpty()) out.write(Command.encode(1 << 20, "AUTH", old.at.password()));
            out.write(Command.encode(1 << 20, "DEBUG", "SLEEP", 15));
            long at = replaced(old, slot(tag));
            sleeping.close();
            return at;
        });
        assertTrue(outcome.late < 2500, "the client was late: " + outcome.late);
        assertTrue(outcome.stopOfTheOthers < 2000, "the other servers were held up: " + outcome.stopOfTheOthers);
    }

    private void move(int slot, Node from, Node to, long betweenKeys) throws Exception {
        send(to.at, "CLUSTER", "SETSLOT", slot, "IMPORTING", from.id);
        send(from.at, "CLUSTER", "SETSLOT", slot, "MIGRATING", to.id);
        while (true) {
            List<?> keys = (List<?>) send(from.at, "CLUSTER", "GETKEYSINSLOT", slot, 1);
            if (keys.isEmpty()) break;
            List<Object> command = new ArrayList<>(List.of("MIGRATE", "127.0.0.1", to.at.port(), "", 0, 5000));
            if (!to.at.password().isEmpty()) command.addAll(List.of("AUTH", to.at.password()));
            command.add("KEYS");
            command.addAll(keys);
            assertEquals("OK", send(from.at, command.toArray()));
            Thread.sleep(betweenKeys);
        }
        send(to.at, "CLUSTER", "SETSLOT", slot, "NODE", to.id);
        send(from.at, "CLUSTER", "SETSLOT", slot, "NODE", to.id);
        for (Node other : primaries()) {
            if (!other.id.equals(to.id) && !other.id.equals(from.id)) send(other.at, "CLUSTER", "SETSLOT", slot, "NODE", to.id);
        }
    }

    /** Keys move one by one while they are written, so both kinds of redirect happen, to single commands and to blocks. */
    @Test void aSlotThatMoves() throws Exception {
        var primaries = primaries();
        Node from = primaries.getFirst(), to = primaries.get(1);
        String tag = tagIn(from);
        try {
            Outcome outcome = through("moved", tag, tagIn(primaries.get(2)), () -> {
                move(slot(tag), from, to, 20);
                return System.nanoTime();
            });
            assertEquals(0, outcome.lost);
            assertEquals(0, outcome.failed);
        } finally {
            move(slot(tag), to, from, 0);
        }
    }

    @Test void everyPrimaryTellsOfChangesAlsoAfterAFailover() throws Exception {
        List<String> heard = new CopyOnWriteArrayList<>();
        redis.follow(redis.key("seen:"), heard::addAll, () -> heard.add("lost"));
        var moved = new AtomicInteger();
        redis.failedOver(moved::incrementAndGet);
        try (Redis other = open()) {
            other.ready();
            Map<String, String> keys = new HashMap<>();
            for (Node node : primaries()) keys.put(node.id, "seen:{" + tagIn(node) + "}");
            for (String key : keys.values()) {
                other.run("SET", other.key(key), "a");
                await(() -> heard.contains("cluster:" + key), 3000);
                Thread.sleep(100);
                assertEquals(1, heard.stream().filter(("cluster:" + key)::equals).count(), "told once");
            }
            Node old = primaries().getFirst();
            String key = keys.get(old.id);
            send(replicaOf(old).at, "CLUSTER", "FAILOVER");
            replaced(old, slot(tagIn(old)));
            await(() -> moved.get() > 0, 10_000);
            settled();
            heard.clear();
            Thread.sleep(500);
            other.run("SET", other.key(key), "b");
            await(() -> heard.contains("cluster:" + key), 3000);
            Thread.sleep(100);
            assertEquals(List.of("cluster:" + key), heard, "told once, by the primary it is now");
        }
    }

    /** As the reader of events does. */
    @Test void whoWaitsGoesToTheNewPrimary() throws Exception {
        Node old = primaries().getFirst();
        String tag = tagIn(old);
        String stream = redis.key("stream:{" + tag + "}");
        var waiting = redis.waiting();
        var got = new CopyOnWriteArrayList<Object>();
        var running = new AtomicBoolean(true);
        Thread reader = Thread.ofVirtual().start(() -> {
            String last = "0-0";
            while (running.get()) {
                try {
                    if (waiting.call(Duration.ofSeconds(10), "XREAD", "BLOCK", 10_000, "STREAMS", stream, last) instanceof Map<?, ?> streams) {
                        for (Object entry : (List<?>) streams.values().iterator().next()) {
                            last = (String) ((List<?>) entry).getFirst();
                            got.add(((List<?>) ((List<?>) entry).getLast()).getLast());
                        }
                    }
                } catch (RedisException away) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        });
        redis.run("XADD", stream, "*", "v", "before");
        await(() -> got.contains("before"), 2000);
        send(replicaOf(old).at, "CLUSTER", "FAILOVER");
        replaced(old, slot(tag));
        settled();
        redis.run("XADD", stream, "*", "v", "after");
        // well before the 10 seconds that one question waits
        await(() -> got.contains("after"), 3000);
        running.set(false);
        waiting.close();
        reader.interrupt();
        reader.join();
    }
}
