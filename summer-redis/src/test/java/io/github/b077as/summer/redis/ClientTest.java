package io.github.b077as.summer.redis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the client does with servers that are hostile, slow or gone. */
@Timeout(60)
class ClientTest {
    private static Redis redis(String url, long millis) { return new Redis(url, "", "", Duration.ofMillis(millis), "", "1MB", "", false, "", ""); }

    private static Object read(String answer) throws IOException {
        return new Answers(new ByteArrayInputStream(answer.getBytes(StandardCharsets.UTF_8)), 1000).next();
    }

    // ---------------------------------------------------------------- the protocol

    @Test void everyKindOfAnswer() throws IOException {
        assertEquals("OK", read("+OK\r\n"));
        assertEquals(-12L, read(":-12\r\n"));
        assertEquals(Long.MAX_VALUE, read(":9223372036854775807\r\n"));
        assertEquals(Long.MIN_VALUE, read(":-9223372036854775808\r\n"));
        assertNull(read("_\r\n"));
        assertNull(read("$-1\r\n"));
        assertNull(read("*-1\r\n"));
        assertEquals(true, read("#t\r\n"));
        assertEquals(1.5, read(",1.5\r\n"));
        assertEquals(Double.NEGATIVE_INFINITY, read(",-inf\r\n"));
        assertEquals("123456789012345678901234567890", read("(123456789012345678901234567890\r\n"));
        assertArrayEquals("a\r\nb".getBytes(), (byte[]) read("$4\r\na\r\nb\r\n"));
        assertEquals("hi", Answers.text(read("=6\r\ntxt:hi\r\n")));
        assertEquals(new Answers.Refused("ERR no"), read("-ERR no\r\n"));
        assertEquals(new Answers.Refused("ERR no"), read("!6\r\nERR no\r\n"));
        assertEquals(List.of("a", 1L), Answers.text(read("*2\r\n$1\r\na\r\n:1\r\n")));
        assertEquals(Map.of("a", List.of("b")), Answers.text(read("%1\r\n$1\r\na\r\n~1\r\n$1\r\nb\r\n")));
        assertEquals("x", Answers.text(read("|1\r\n+ttl\r\n:3\r\n$1\r\nx\r\n")), "what is said about an answer is not the answer");
        assertInstanceOf(Answers.Push.class, read(">1\r\n+hello\r\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP/1.1 400 Bad Request\r\n", "\u0015\u0003\u0001", ":\r\n", ":1x\r\n", ":-\r\n", ":99999999999999999999\r\n", ":9223372036854775808\r\n", ":1\n",
            "$-2\r\n", "$99999999999\r\n", "$2\r\nabc\r\n", "$3\r\nab\r\n", "*-7\r\n", "*2000000000\r\n", "#x\r\n", ",one\r\n", "*1\r\n>1\r\n+x\r\n", "$?\r\n", "$1\r\n", "+no end", ""})
    void whatIsNoAnswerEndsTheConnection(String answer) { assertThrows(IOException.class, () -> read(answer)); }

    @Test void aDeepAnswerEndsTheConnection() { assertThrows(IOException.class, () -> read("*1\r\n".repeat(100_000))); }

    @Test void aLineHasAnEnd() { assertThrows(IOException.class, () -> read("+" + "x".repeat(100_000))); }

    /** Read to its end and thrown away: the next answer is the next one. */
    @Test void aLargeValueIsLeftOut() throws IOException {
        var in = new Answers(new ByteArrayInputStream(("*2\r\n$2000\r\n" + "x".repeat(2000) + "\r\n:1\r\n+next\r\n").getBytes()), 1000);
        assertTrue(assertInstanceOf(Answers.Refused.class, in.next()).text().contains("redis.max-value allows 1000"));
        assertEquals("next", in.next());
    }

    @Test void anAnswerOfManySmallPartsIsLimitedToo() throws IOException {
        int n = Answers.LARGEST / 48 + 10;
        var in = new Answers(new ByteArrayInputStream(("*" + n + "\r\n" + ":1\r\n".repeat(n) + "+next\r\n").getBytes()), 1000);
        assertInstanceOf(Answers.Refused.class, in.next());
        assertEquals("next", in.next());
    }

    /** A message that is too large is no answer to a command: taken for one, every answer after it would go to the wrong caller. */
    @Test void aMessageTooLargeEndsTheConnection() {
        assertThrows(IOException.class, () -> read(">2\r\n$10\r\ninvalidate\r\n*1\r\n$2000\r\n" + "x".repeat(2000) + "\r\n+next\r\n"));
    }

    @Test void longLinesCountAgainstTheLimit() throws IOException {
        byte[] line = ("+" + "x".repeat(65_000) + "\r\n").getBytes();
        int n = Answers.LARGEST / 65_000 + 10;
        List<java.io.InputStream> parts = new ArrayList<>(List.of(new ByteArrayInputStream(("*" + n + "\r\n").getBytes())));
        for (int i = 0; i < n; i++) parts.add(new ByteArrayInputStream(line));
        var in = new Answers(new java.io.SequenceInputStream(java.util.Collections.enumeration(parts)), 1000);
        assertInstanceOf(Answers.Refused.class, in.next());
    }

    /** Whoever closes it while answers arrive, an answer goes to the call that it is for, or to none. */
    @Test void aConnectionThatIsClosedMeanwhile() throws Exception {
        int commands = 300;
        try (var server = new ServerSocket(0); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 300; round++) {
                var tcp = new Socket("127.0.0.1", server.getLocalPort());
                var peer = server.accept();
                threads.submit(() -> {
                    var in = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
                    var all = new StringBuilder();
                    for (int i = 0; i < commands; i++) {
                        for (int skipped = 0; skipped < 4; skipped++) in.readLine();
                        String id = in.readLine();
                        all.append('$').append(id.length()).append("\r\n").append(id).append("\r\n");
                    }
                    peer.getOutputStream().write(all.toString().getBytes(StandardCharsets.UTF_8));
                    return null;
                });
                var line = new Line(tcp, tcp, 1000, 5_000_000_000L, push -> { }, () -> { }, "summer-redis-test");
                List<Line.Call> calls = new ArrayList<>();
                for (int i = 0; i < commands; i++) calls.add(line.submit(Command.encode(1000, "ECHO", i), 1, System.nanoTime() + 5_000_000_000L));
                var closing = threads.submit(() -> {
                    while (calls.getFirst().state < 2) Thread.onSpinWait();
                    line.fail(new IOException("closed meanwhile"));
                });
                for (int i = 0; i < commands; i++) {
                    try {
                        assertEquals(String.valueOf(i), Answers.text(line.await(calls.get(i))[0]), "round " + round);
                    } catch (RedisException | Line.NotSent broken) {
                        // it says that there is no answer
                    }
                }
                closing.get();
                peer.close();
            }
        }
    }

    /** A block that a replica refuses says so in its second answer and later, not in the first. */
    @Test void aBlockOnAReplicaLeavesTheConnection() throws IOException {
        try (var server = new FakeServer((command, out, socket) -> switch (command.getFirst()) {
            case "SET" -> "-READONLY You can't write against a read only replica.\r\n";
            case "EXEC" -> "-EXECABORT Transaction discarded because of previous errors.\r\n";
            default -> null;
        }); Redis redis = redis(server.url(), 1000)) {
            redis.ready();
            assertThrows(RedisException.class, () -> redis.atomic(all -> all.run("SET", "a", "b")));
            redis.run("PING");
            assertEquals(2, server.connections.get());
        }
    }

    // ---------------------------------------------------------------- what is sent

    private static String sent(Object... command) { return new String(Command.encode(1000, command), StandardCharsets.UTF_8); }

    @Test void aValueCannotBecomeACommand() {
        assertEquals("*3\r\n$3\r\nSET\r\n$1\r\nk\r\n$21\r\nx\r\n*1\r\n$8\r\nFLUSHALL\r\n\r\n", sent("SET", "k", "x\r\n*1\r\n$8\r\nFLUSHALL\r\n"));
        assertEquals("*1\r\n$7\r\na\u00e8\u20ac\u0000\r\n", sent("a\u00e8\u20ac\u0000"), "with the length in bytes");
        assertEquals("*4\r\n$1\r\n5\r\n$3\r\n1.5\r\n$1\r\n2\r\n$4\r\n-inf\r\n", sent(5, 1.5, 2.0, Double.NEGATIVE_INFINITY));
    }

    @Test void whatHasNoTextIsRefused() {
        for (Object bad : new Object[] {new Object(), List.of("a"), new String[] {"a"}, Double.NaN, "half \ud800", "x".repeat(1001)}) {
            assertThrows(IllegalArgumentException.class, () -> sent("SET", bad), String.valueOf(bad));
        }
        assertThrows(IllegalArgumentException.class, () -> sent("SET", null));
        assertThrows(IllegalArgumentException.class, () -> sent());
    }

    /** One of these would leave everybody else without answers. */
    @Test void whatWouldTakeTheConnectionIsRefused() throws IOException {
        try (var server = new FakeServer((command, out, socket) -> null); Redis redis = redis(server.url(), 1000)) {
            for (Object[] command : new Object[][] {{"SUBSCRIBE", "x"}, {"subscribe", "x"}, {"BLPOP", "x", 0}, {"MULTI"}, {"SELECT", 1}, {"HELLO", 2}, {"CLIENT", "reply", "off"},
                    {"XREAD", "BLOCK", 0, "STREAMS", "x", "$"}, {"MONITOR"}, {"RESET"}, {"SCRIPT", "DEBUG", "YES"}, {"REPLCONF", "ACK", 0}, {"SUBSCRIBE".getBytes(), "x"},
                    {"CLIENT", "reply".getBytes(), "off"}, {"XREADGROUP", "GROUP", "streams", "c", "BLOCK", 0, "STREAMS", "x", ">"}, {}}) {
                assertThrows(IllegalArgumentException.class, () -> redis.run(command));
                assertThrows(IllegalArgumentException.class, () -> redis.atomic(all -> all.run(command)));
            }
            assertEquals(0, server.connections.get());
            redis.run("XREAD", "COUNT", 1, "STREAMS", "block", "0");
            redis.run("CLIENT", "ID");
        }
    }

    // ---------------------------------------------------------------- the settings

    @Test void addresses() {
        assertEquals(new Address("h", 6379, false, "", "", 0), Address.of("redis://h", "", ""));
        assertEquals(new Address("h", 1, true, "me", "p w+", 3), Address.of("rediss://me:p%20w+@h:1/3", "", ""));
        assertEquals(new Address("::1", 6379, false, "", "p", 0), Address.of("redis://:p@[::1]", "", ""));
        assertEquals("other", Address.of("redis://me:secret@h", "", "other").password(), "the setting of its own wins");
        for (String wrong : List.of("http://h", "h:6379", "redis://", "redis://h/x", "redis://h?x=secret", "redis://u:sec#ret@h", "redis://u:sec ret@h")) {
            var e = assertThrows(IllegalArgumentException.class, () -> Address.of(wrong, "", ""), wrong);
            assertFalse(e.getMessage().contains("ret"), e.getMessage());
            assertNull(e.getCause());
        }
        assertFalse(Address.of("redis://u:secret@h", "", "").toString().contains("secret"));
    }

    @Test void aPasswordDoesNotGoToAnotherMachineUnencrypted() {
        for (String url : List.of("redis://:pw@redis.example.com", "redis://:pw@10.0.0.1", "redis://:pw@127.0.0.1.example.com", "redis://:pw@localhost.example.com")) {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> redis(url, 1000)).getMessage().contains("rediss://"), url);
        }
        redis("redis://:pw@127.0.0.1", 1000).close();
        redis("redis://:pw@localhost", 1000).close();
        redis("rediss://:pw@redis.example.com", 1000).close();
        redis("redis://redis.example.com", 1000).close();
        new Redis("redis://:pw@redis.example.com", "", "", Duration.ofSeconds(1), "", "1MB", "", true, "", "").close();
    }

    @Test void onlyServersThatKnowTheCommands() {
        Link.supported("redis", "8.4.0");
        Link.supported("redis", "8.12.2");
        Link.supported("redis", "9.0.0");
        Link.supported("valkey", "9.2.0");
        Link.supported("valkey", "10.0.1");
        for (String old : List.of("redis 8.2.13", "redis 7.4.0", "valkey 9.1.5", "valkey 8.1.0", "redis x", "redis ", "dragonfly 99.1", "null null")) {
            String[] parts = old.split(" ", 2);
            assertTrue(assertThrows(RedisException.class, () -> Link.supported(parts[0], parts[1])).getMessage().contains("Redis 8.4 or newer"), old);
        }
    }

    @Test void whatIsWrongShowsAtTheStart() throws IOException {
        record Case(String hello, String said) { }
        for (Case c : List.of(new Case("-NOAUTH HELLO must be called with the client already authenticated\r\n", "set redis.password"),
                new Case("-WRONGPASS invalid username-password pair\r\n", "does not accept redis.user"),
                new Case(FakeServer.HELLO.replace("8.12.2", "7.2.10"), "it is redis 7.2.10"),
                new Case(FakeServer.HELLO.replace("$6\r\nmaster", "$7\r\nreplica"), "a replica"),
                new Case("%1\r\n+mode\r\n+cluster\r\n".replace("%1", "%3").replace("+mode", "+server\r\n+redis\r\n+version\r\n+8.12.2\r\n+mode"), "Redis Cluster"),
                new Case("HTTP/1.1 400 Bad Request\r\n\r\n", "another server"),
                new Case("+OK\r\n", "does not greet"))) {
            try (var server = new FakeServer((command, out, socket) -> command.getFirst().equals("HELLO") ? c.hello : null); Redis redis = redis(server.url(), 1000)) {
                String said = assertThrows(RedisException.class, redis::ready).getMessage();
                assertTrue(said.contains(c.said), said);
            }
        }
        int free;
        try (ServerSocket s = new ServerSocket(0)) {
            free = s.getLocalPort();
        }
        try (Redis redis = redis("redis://127.0.0.1:" + free, 300)) {
            assertTrue(assertThrows(RedisException.class, redis::ready).getMessage().contains("cannot connect to Redis at 127.0.0.1:" + free));
        }
    }

    @Test void thePasswordAndTheDatabaseAreSaidFirst() throws IOException {
        try (var server = new FakeServer((command, out, socket) -> null);
             Redis redis = new Redis(server.url() + "/4", "me", "pw", Duration.ofSeconds(1), "app:", "1MB", "", false, "", "")) {
            redis.values("cart", String.class, Duration.ofSeconds(5)).put(7, "x");
            assertEquals(List.of(List.of("HELLO", "3", "AUTH", "me", "pw"), List.of("SELECT", "4"), List.of("SET", "app:cart:7", "\"x\"", "PX", "5000")), server.commands);
        }
    }

    // ---------------------------------------------------------------- when it breaks

    private static long millis(Runnable work) {
        long start = System.nanoTime();
        assertThrows(RedisException.class, work::run);
        return (System.nanoTime() - start) / 1_000_000;
    }

    /** What may have arrived is not sent again: it could count twice. */
    @Test void aCommandWithoutAnAnswerIsNotRepeated() throws IOException {
        AtomicInteger seen = new AtomicInteger();
        try (var server = new FakeServer((command, out, socket) -> {
            if (!command.getFirst().equals("INCR")) return null;
            seen.incrementAndGet();
            socket.close();
            return "";
        }); Redis redis = redis(server.url(), 1000)) {
            redis.ready();
            assertTrue(assertThrows(RedisException.class, () -> redis.run("INCR", "x")).getMessage().contains("may have been carried out or not"));
            assertEquals("OK", redis.run("SET", "a", "b"), "on a new connection");
            assertEquals(1, seen.get());
            assertEquals(2, server.connections.get());
        }
    }

    @Test void aServerThatSaysNothingIsLeft() throws IOException {
        try (var server = new FakeServer((command, out, socket) -> {
            if (command.getFirst().equals("GET")) Thread.sleep(5000);
            return null;
        }); Redis redis = redis(server.url(), 300)) {
            redis.ready();
            long took = millis(() -> redis.run("GET", "x"));
            assertTrue(took >= 250 && took < 2500, took + " ms");
            assertEquals("OK", redis.run("SET", "a", "b"), "the next one does not wait behind it");
            assertEquals(2, server.connections.get());
        }
    }

    /** It takes nothing any more, so that whoever writes for all is stuck: nobody waits for much longer than the timeout. */
    @Test void aServerThatDoesNotReadIsLeft() throws Exception {
        var stuck = new java.util.concurrent.CountDownLatch(1);
        try (var server = new FakeServer((command, out, socket) -> {
            if (command.getFirst().equals("SET")) stuck.await();
            return null;
        }); Redis redis = redis(server.url(), 500); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            redis.ready();
            String large = "x".repeat(1_000_000);
            long start = System.nanoTime();
            List<Future<?>> all = new ArrayList<>();
            for (int i = 0; i < 40; i++) all.add(threads.submit(() -> assertThrows(RedisException.class, () -> redis.run("SET", "k", large))));
            for (Future<?> each : all) each.get();
            assertTrue(System.nanoTime() - start < 3_000_000_000L, "took " + (System.nanoTime() - start) / 1_000_000 + " ms");
            stuck.countDown();
        }
    }

    /** One that is slow, while the others are answered: only its caller gives up, and in time. */
    @Test void whoWaitsTooLongIsWoken() throws Exception {
        try (var server = new FakeServer((command, out, socket) -> null); Redis redis = redis(server.url(), 400)) {
            redis.ready();
            server.behave((command, out, socket) -> {
                if (command.getFirst().equals("SLOW")) Thread.sleep(5000);      // far later than the time limit: a slow machine has room
                return null;
            });
            long start = System.nanoTime();
            assertTrue(assertThrows(RedisException.class, () -> redis.run("SLOW")).getMessage().contains("in time"));
            long took = (System.nanoTime() - start) / 1_000_000;
            assertTrue(took >= 400 && took < 2500, "after " + took + " ms");
        }
    }

    /** One that is only slow keeps its connection, and a late answer is not taken for that of the next command. */
    @Test void aLateAnswerIsNobodyElses() throws Exception {
        try (var server = new FakeServer((command, out, socket) -> {
            if (!command.getFirst().equals("GET")) return null;
            if (command.get(1).equals("slow")) {
                for (int i = 0; i < 8; i++) {       // still there: something comes all the time
                    out.write(">1\r\n+hm\r\n".getBytes());
                    out.flush();
                    Thread.sleep(100);
                }
            }
            return "$" + command.get(1).length() + "\r\n" + command.get(1) + "\r\n";
        }); Redis redis = redis(server.url(), 500)) {
            redis.ready();
            assertTrue(assertThrows(RedisException.class, () -> redis.run("GET", "slow")).getMessage().contains("in time"));
            Thread.sleep(450);
            assertEquals("next", redis.run("GET", "next"));
            assertEquals(1, server.connections.get());
        }
    }

    /** Nobody waits for one that has been away for a while. */
    @Test void whileItIsAwayCommandsFailAtOnce() throws Exception {
        var server = new FakeServer((command, out, socket) -> null);
        try (server; Redis redis = redis(server.url(), 300)) {
            redis.ready();
            server.close();
            millis(() -> redis.run("GET", "x"));
            Thread.sleep(400);
            long took = millis(() -> redis.run("GET", "x"));
            assertTrue(took < 200, took + " ms");
            assertFalse(redis.connected());
        }
    }

    @Test void whoWaitsIsToldWhenItCloses() throws Exception {
        try (var server = new FakeServer((command, out, socket) -> {
            if (command.getFirst().equals("GET") || command.getFirst().equals("BLPOP")) Thread.sleep(20_000);
            return null;
        }); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Redis redis = redis(server.url(), 10_000);
            redis.ready();
            var own = redis.waiting();
            Future<?> shared = threads.submit(() -> assertThrows(RedisException.class, () -> redis.run("GET", "x")));
            Future<?> waits = threads.submit(() -> assertThrows(RedisException.class, () -> own.call(Duration.ofSeconds(15), "BLPOP", "x", 15)));
            Thread.sleep(300);
            long start = System.nanoTime();
            redis.close();
            shared.get();
            waits.get();
            assertTrue(System.nanoTime() - start < 2_000_000_000L);
            assertThrows(RedisException.class, () -> redis.run("GET", "x"));
        }
    }

    /** The server's own words can repeat what was sent. */
    @Test void anErrorDoesNotRepeatTheArguments() throws IOException {
        try (var server = new FakeServer((command, out, socket) -> command.getFirst().equals("FOO") ? "-ERR unknown command 'FOO', with args beginning with: 'secret' \r\n" : null);
             Redis redis = redis(server.url(), 1000)) {
            assertEquals("Redis refused: ERR unknown command 'FOO'", assertThrows(RedisException.class, () -> redis.run("FOO", "secret")).getMessage());
        }
    }

    /** After a failover the old server takes no more changes. Its name leads to the new one. */
    @Test void aServerThatBecameAReplicaIsLeft() throws IOException {
        AtomicInteger said = new AtomicInteger();
        try (var server = new FakeServer((command, out, socket) -> command.getFirst().equals("SET") && said.getAndIncrement() == 0
                ? "-READONLY You can't write against a read only replica.\r\n" : null); Redis redis = redis(server.url(), 1000)) {
            assertThrows(RedisException.class, () -> redis.run("SET", "a", "b"));
            assertEquals("OK", redis.run("SET", "a", "b"));
            assertEquals(2, server.connections.get());
        }
    }

    // ---------------------------------------------------------------- being told

    @Test void aLostConnectionAndAnEmptiedServerAreTold() throws Exception {
        List<String> heard = new CopyOnWriteArrayList<>();
        try (var server = new FakeServer((command, out, socket) -> switch (command.getFirst()) {
            case "SAY" -> ">2\r\n$10\r\ninvalidate\r\n*1\r\n$7\r\ncache:1\r\n+OK\r\n";
            case "EMPTY" -> ">2\r\n$10\r\ninvalidate\r\n_\r\n+OK\r\n";
            case "ODD" -> ">0\r\n>1\r\n:1\r\n>2\r\n:1\r\n:2\r\n+OK\r\n";
            default -> null;
        }); Redis redis = redis(server.url(), 1000)) {
            redis.follow("cache:", keys -> heard.addAll(keys), () -> heard.add("lost"));
            redis.ready();
            redis.run("ODD");
            redis.run("SAY");
            redis.run("EMPTY");
            assertEquals(List.of("cache:1", "lost"), heard);
            server.drop();
            for (int i = 0; i < 1000 && heard.size() < 3; i++) Thread.sleep(2);     // what is sent before it is noticed gets no answer
            redis.run("SAY");
            assertEquals(List.of("cache:1", "lost", "lost", "cache:1"), heard);
            assertEquals(2, server.commands.stream().filter(c -> c.equals(List.of("CLIENT", "TRACKING", "ON", "BCAST", "PREFIX", "cache:", "NOLOOP"))).count(), "on each connection");
        }
    }

    /** Many threads, answers cut into pieces, and a connection that breaks again and again: nobody gets what is not theirs. */
    @Test void everybodyGetsTheirOwnAnswer() throws Exception {
        AtomicInteger count = new AtomicInteger();
        java.util.Set<String> seen = java.util.concurrent.ConcurrentHashMap.newKeySet();
        List<String> twice = new CopyOnWriteArrayList<>();
        try (var server = new FakeServer((command, out, socket) -> {
            if (!command.getFirst().equals("ECHO")) return null;
            int n = count.incrementAndGet();
            if (!seen.add(command.get(1))) twice.add(command.get(1));
            if (n % 997 == 0) {
                socket.close();
                return "";
            }
            String answer = "$" + command.get(1).length() + "\r\n" + command.get(1) + "\r\n";
            if (n % 50 != 0) return answer;
            out.write(answer.substring(0, 3).getBytes());
            out.flush();
            return answer.substring(3);
        }); Redis redis = redis(server.url(), 3000); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            AtomicInteger failed = new AtomicInteger();
            List<Future<?>> all = new ArrayList<>();
            for (int t = 0; t < 50; t++) {
                int thread = t;
                all.add(threads.submit(() -> {
                    for (int i = 0; i < 200; i++) {
                        String mine = thread + "-" + i;
                        try {
                            assertEquals(mine, redis.run("ECHO", mine));
                        } catch (RedisException broken) {
                            failed.incrementAndGet();
                        }
                    }
                }));
            }
            for (Future<?> f : all) f.get();
            assertTrue(server.connections.get() > 5, "it broke");
            assertTrue(failed.get() < 1000, failed + " failed");
            assertEquals(List.of(), twice, "what may have arrived is not sent again");
            assertTrue(count.get() + failed.get() >= 50 * 200, "nobody was told that it worked if it did not");
        }
    }
}
