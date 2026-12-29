package io.github.b077as.summer.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Failovers of real Sentinels: {@code -Dsummer.test.sentinel=redis-sentinel://127.0.0.1:26390,.../mymaster}, set up by
 * {@code .github/redis/sentinel.sh}. The primary is switched, shut down and made to hang.
 */
@Timeout(120)
@EnabledIfSystemProperty(named = "summer.test.sentinel", matches = ".+")
class SentinelServerTest {
    private final String url = System.getProperty("summer.test.sentinel");
    private final Target target = Target.of(url, "", System.getProperty("summer.test.redis.password", ""), "", System.getProperty("summer.test.sentinel.password", ""));
    private Redis redis;

    @BeforeEach void connect() throws Exception {
        settled();
        redis = open();
        redis.ready();
    }

    @AfterEach void close() {
        redis.close();
    }

    private Redis open() {
        return new Redis(url, "", target.server().password(), Duration.ofSeconds(2), "failover:", "1MB", System.getProperty("summer.test.redis.trust", ""), false, "",
                target.sentinels().getFirst().password());
    }

    // ---------------------------------------------------------------- the test's own hand on the servers

    /** One command on a connection of its own. */
    private Object send(Address to, Object... command) throws IOException {
        Socket tcp = new Socket();
        try (tcp) {
            tcp.connect(new InetSocketAddress(to.host(), to.port()), 2000);
            tcp.setSoTimeout(3000);
            Socket socket = to.tls() ? Redis.sockets(System.getProperty("summer.test.redis.trust", "")).createSocket(tcp, to.host(), to.port(), true) : tcp;
            var in = new Answers(socket.getInputStream(), 1 << 20);
            if (!to.password().isEmpty()) {
                socket.getOutputStream().write(Command.encode(1 << 20, "AUTH", to.password()));
                Answers.text(in.next());
            }
            socket.getOutputStream().write(Command.encode(1 << 20, command));
            return Answers.text(in.next());
        }
    }

    private Object sentinel(Object... command) throws IOException { return send(target.sentinels().getFirst(), command); }

    private int primaryPort() throws IOException { return Integer.parseInt((String) ((List<?>) sentinel("SENTINEL", "get-master-addr-by-name", target.primary())).get(1)); }

    private Address primary() throws IOException { return target.server().at("127.0.0.1", primaryPort()); }

    private static Map<String, String> pairs(Object answer) {
        var out = new java.util.HashMap<String, String>();
        if (answer instanceof Map<?, ?> map) map.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
        else for (int i = 0; i + 1 < ((List<?>) answer).size(); i += 2) out.put((String) ((List<?>) answer).get(i), (String) ((List<?>) answer).get(i + 1));
        return out;
    }

    /** A primary with two replicas that follow it, as all three Sentinels see it. */
    private void settled() throws Exception {
        long until = System.nanoTime() + 60_000_000_000L;
        while (true) {
            try {
                var ports = new HashSet<String>();
                int good = 0;
                for (Address one : target.sentinels()) {
                    var master = pairs(send(one, "SENTINEL", "MASTER", target.primary()));
                    ports.add(master.get("port"));
                    long replicas = ((List<?>) send(one, "SENTINEL", "REPLICAS", target.primary())).stream().map(SentinelServerTest::pairs)
                            .filter(r -> r.get("flags").equals("slave") && "ok".equals(r.get("master-link-status")) && ports.contains(r.get("master-port"))).count();
                    if (master.get("flags").equals("master") && replicas == 2) good++;
                }
                if (good == target.sentinels().size() && ports.size() == 1) return;
            } catch (IOException | RedisException e) {
                // one of them is coming back
            }
            assertTrue(System.nanoTime() < until, "the servers did not settle");
            Thread.sleep(200);
        }
    }

    /** Sentinel refuses for a while after the last failover. */
    private void failOver() throws Exception {
        long until = System.nanoTime() + 30_000_000_000L;
        while (true) {
            try {
                sentinel("SENTINEL", "FAILOVER", target.primary());
                return;
            } catch (RedisException e) {
                assertTrue(System.nanoTime() < until, e.getMessage());
                Thread.sleep(500);
            }
        }
    }

    private static void await(BooleanSupplier done, long millis) throws InterruptedException {
        long until = System.nanoTime() + millis * 1_000_000;
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "not within " + millis + " ms");
            Thread.sleep(10);
        }
    }

    // ---------------------------------------------------------------- failovers

    /**
     * 40 threads write while {@code trouble} happens. They must end up on the new primary, and no write may be there twice. Writes that
     * the old primary took and did not pass on are lost: that is how Redis replicates, and the number is printed.
     */
    private void through(String what, ThrowingRunnable trouble) throws Exception {
        int before = primaryPort();
        String list = redis.key("written:" + what);
        redis.run("DEL", list);
        var running = new AtomicBoolean(true);
        var acknowledged = new ConcurrentLinkedQueue<String>();
        var sent = new AtomicInteger();
        var failed = new AtomicInteger();
        var times = new ConcurrentLinkedQueue<long[]>();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> all = new ArrayList<>();
            for (int t = 0; t < 40; t++) {
                int thread = t;
                all.add(threads.submit(() -> {
                    for (int i = 0; running.get(); i++) {
                        String id = thread + "-" + i;
                        sent.incrementAndGet();
                        long start = System.nanoTime();
                        try {
                            redis.run("RPUSH", list, id);
                            acknowledged.add(id);
                            times.add(new long[] {start, System.nanoTime()});
                        } catch (RedisException broken) {
                            failed.incrementAndGet();
                        }
                        Thread.sleep(2);
                    }
                    return null;
                }));
            }
            long began, switched;
            try {
                Thread.sleep(500);
                began = System.nanoTime();
                trouble.run();
                long until = System.nanoTime() + 30_000_000_000L;
                while (primaryPort() == before) {
                    assertTrue(System.nanoTime() < until, "no failover");
                    Thread.sleep(10);
                }
                switched = System.nanoTime();
                settled();
                Thread.sleep(500);
            } finally {
                // or a test that fails waits for its writers until it times out
                running.set(false);
            }
            for (Future<?> each : all) each.get();

            // the longest time in which no write was done, and how much of it was after Sentinel already had the new primary
            var done = times.stream().mapToLong(x -> x[1]).sorted().toArray();
            long stop = 0, late = 0;
            for (int i = 1; i < done.length; i++) {
                if (done[i] <= began) continue;
                stop = Math.max(stop, done[i] - done[i - 1]);
                if (done[i] > switched) late = Math.max(late, done[i] - Math.max(done[i - 1], switched));
            }
            List<?> stored = (List<?>) redis.run("LRANGE", list, 0, -1);
            var unique = new HashSet<>(stored);
            long lost = acknowledged.stream().filter(id -> !unique.contains(id)).count();
            System.out.printf("%s: longest stop %d ms, of it %d ms after Sentinel had the new primary (which took %d ms); %d written, %d failed, %d lost in replication%n",
                    what, stop / 1_000_000, late / 1_000_000, (switched - began) / 1_000_000, acknowledged.size(), failed.get(), lost);
            assertEquals(stored.size(), unique.size(), "written twice");
            assertTrue(stored.size() <= sent.get());
            assertTrue(late < 1_000_000_000L, "the client was late");
            assertNotEquals(before, primaryPort());
            assertEquals("OK", redis.run("SET", redis.key("after"), "x"));
            assertEquals("x", send(primary(), "GET", redis.key("after")));
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    @Test void aFailoverThatSentinelIsAskedFor() throws Exception { through("asked", this::failOver); }

    @Test void aPrimaryThatDies() throws Exception {
        through("died", () -> {
            try {
                send(primary(), "SHUTDOWN", "NOSAVE");
            } catch (IOException closedAsAsked) {
                // it does not answer this one
            }
        });
    }

    /** It keeps its connections and says nothing. */
    @Test void aPrimaryThatHangs() throws Exception {
        Address old = primary();
        try {
            through("hung", () -> send(primary(), "CLIENT", "PAUSE", 20_000, "ALL"));
        } finally {
            try {
                send(old, "CLIENT", "UNPAUSE");
            } catch (IOException | RedisException e) {
                // Sentinel has closed it
            }
        }
    }

    @Test void changesAreToldByTheNewPrimaryToo() throws Exception {
        List<String> heard = new CopyOnWriteArrayList<>();
        redis.follow(redis.key("seen:"), heard::addAll, () -> heard.add("lost"));
        AtomicInteger moved = new AtomicInteger();
        redis.failedOver(moved::incrementAndGet);
        try (Redis other = open()) {
            other.ready();
            other.run("SET", other.key("seen:1"), "a");
            await(() -> heard.contains("failover:seen:1"), 2000);
            int before = primaryPort();
            failOver();
            await(() -> moved.get() == 1, 20_000);
            assertNotEquals(before, primaryPort());
            heard.clear();
            await(() -> redis.connected(), 2000);
            settled();
            Thread.sleep(500);
            other.run("SET", other.key("seen:2"), "b");
            await(() -> heard.contains("failover:seen:2"), 3000);
        }
    }

    /** As the reader of events does. */
    @Test void whoWaitsGoesToTheNewPrimary() throws Exception {
        String stream = redis.key("stream");
        redis.run("DEL", stream);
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
        int before = primaryPort();
        failOver();
        await(() -> {
            try {
                return primaryPort() != before;
            } catch (IOException e) {
                return false;
            }
        }, 20_000);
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
