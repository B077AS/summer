package io.github.b077as.summer.redis;

import io.github.b077as.json.TypeRef;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * On a real server: {@code -Dsummer.test.redis=redis://127.0.0.1:6379}. All its connections are closed once. With {@code rediss://},
 * {@code -Dsummer.test.redis.trust=<PEM file>} says whom to trust.
 */
@Timeout(60)
@EnabledIfSystemProperty(named = "summer.test.redis", matches = ".+")
class RedisTest {
    record Item(String name, int count) { }

    record Cart(List<Item> items) {
        static Cart empty() { return new Cart(List.of()); }

        Cart with(Item item) {
            List<Item> more = new ArrayList<>(items);
            more.add(item);
            return new Cart(more);
        }
    }

    private Redis redis;
    private Redis other;

    private static Redis open() {
        return new Redis(System.getProperty("summer.test.redis"), "", "", Duration.ofSeconds(5), "test-" + ProcessHandle.current().pid() + ":", "1MB",
                System.getProperty("summer.test.redis.trust", ""), false, "", "");
    }

    @BeforeEach void connect() {
        redis = open();
        other = open();
    }

    @AfterEach void clean() {
        Object cursor = "0";
        do {
            List<?> found = (List<?>) redis.run("SCAN", cursor, "MATCH", redis.key("*"), "COUNT", 1000);
            for (Object key : (List<?>) found.getLast()) redis.run("DEL", key);
            cursor = found.getFirst();
        } while (!cursor.equals("0"));
        redis.close();
        other.close();
    }

    private static void together(int threads, IntConsumer work) throws Exception {
        try (var all = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> running = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int n = i;
                running.add(all.submit(() -> work.accept(n)));
            }
            for (Future<?> f : running) f.get();
        }
    }

    @Test void values() {
        Values<Cart> carts = redis.values("cart", Cart.class, Duration.ofMinutes(5));
        assertEquals(Optional.empty(), carts.get(1));
        Cart cart = Cart.empty().with(new Item("caff\u00e8 \ud83d\ude00\r\n\u0000", 2));
        carts.put(1, cart);
        assertEquals(Optional.of(cart), carts.get(1));
        assertEquals(Optional.of(cart), other.values("cart", Cart.class, Duration.ofMinutes(5)).get(1L), "1 is 1, whatever its type");
        assertTrue(carts.has(1));
        assertFalse(carts.putIfAbsent(1, Cart.empty()));
        assertTrue(carts.putIfAbsent("two", Cart.empty()));
        assertEquals(Map.of(1, cart), carts.getAll(List.of(1, 99)));
        assertEquals(Map.of(), carts.getAll(List.of()));
        long left = (Long) redis.run("PTTL", redis.key("cart:1"));
        assertTrue(left > 290_000 && left <= 300_000, left + " ms");
        assertEquals(Optional.of(cart), carts.take(1));
        assertEquals(Optional.empty(), carts.take(1));
        assertTrue(carts.remove("two"));
        assertFalse(carts.remove("two"));
        Values<List<Item>> lists = redis.values("list", new TypeRef<List<Item>>() { }, Redis.FOREVER);
        lists.put(UUID.fromString("00000000-0000-0000-0000-000000000001"), cart.items());
        assertEquals(cart.items(), lists.get("00000000-0000-0000-0000-000000000001").orElseThrow());
        assertEquals(-1L, redis.run("PTTL", redis.key("list:00000000-0000-0000-0000-000000000001")));
    }

    @Test void theyEnd() throws Exception {
        Values<String> values = redis.values("short", String.class, Duration.ofMillis(50));
        values.put("a", "b");
        Thread.sleep(80);
        assertEquals(Optional.empty(), values.get("a"));
    }

    @Test void whatIsOfAnotherTypeIsSaidWithoutShowingIt() {
        redis.run("SET", redis.key("cart:1"), "{\"items\":\"secret\"}");
        redis.run("SET", redis.key("cart:2"), "secret");
        Values<Cart> carts = redis.values("cart", Cart.class, Duration.ofMinutes(5));
        for (int i = 1; i < 3; i++) {
            int key = i;
            String said = assertThrows(RedisException.class, () -> carts.get(key)).getMessage();
            assertTrue(said.contains("is not a") && !said.contains("secret"), said);
        }
    }

    @Test void oneNameIsOneThing() {
        redis.values("cart", Cart.class, Duration.ofMinutes(5));
        redis.values("cart", Cart.class, Duration.ofMinutes(5));
        assertThrows(IllegalArgumentException.class, () -> redis.values("cart", Item.class, Duration.ofMinutes(5)));
        assertThrows(IllegalArgumentException.class, () -> redis.counters("cart", Duration.ofMinutes(5)));
        for (String name : List.of("", "a:b", "A", "a b", "summer", "a*")) assertThrows(IllegalArgumentException.class, () -> redis.sets(name, Redis.FOREVER), name);
        for (Duration wrong : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofNanos(5), Duration.ofDays(40_000))) {
            assertThrows(IllegalArgumentException.class, () -> redis.sets("x", wrong), wrong.toString());
        }
        assertThrows(IllegalArgumentException.class, () -> redis.locks("x", Redis.FOREVER));
    }

    @Test void nothingGetsLostInAnUpdate() throws Exception {
        List<Values<Cart>> two = List.of(redis.values("cart", Cart.class, Duration.ofMinutes(5)), other.values("cart", Cart.class, Duration.ofMinutes(5)));
        together(200, i -> two.get(i % 2).update("k", Cart::empty, cart -> cart.with(new Item("i" + i, i))));
        assertEquals(200, two.getFirst().get("k").orElseThrow().items().stream().map(Item::name).distinct().count());
        assertNull(two.getFirst().update("k", Cart::empty, cart -> null));
        assertFalse(two.getFirst().has("k"));
        assertNull(two.getFirst().update("k", Cart::empty, cart -> null), "nor if there was none");
    }

    @Test void counters() throws Exception {
        List<Counters> two = List.of(redis.counters("visits", Duration.ofMinutes(5)), other.counters("visits", Duration.ofMinutes(5)));
        together(100, i -> two.get(i % 2).add("home"));
        assertEquals(100, two.getFirst().get("home"));
        long before = (Long) redis.run("PTTL", redis.key("visits:home"));
        Thread.sleep(20);
        assertEquals(97, two.getFirst().add("home", -3));
        assertTrue((Long) redis.run("PTTL", redis.key("visits:home")) < before, "it lasts from the first one on");
        two.getFirst().reset("home");
        assertEquals(0, two.getLast().get("home"));
        Counters all = redis.counters("all", Redis.FOREVER);
        all.add("x");
        assertEquals(-1L, redis.run("PTTL", redis.key("all:x")));
    }

    @Test void setsAndRankings() {
        for (Duration lifetime : List.of(Duration.ofMinutes(5), Redis.FOREVER)) {
            String suffix = lifetime.equals(Redis.FOREVER) ? "-forever" : "";
            Sets online = redis.sets("online" + suffix, lifetime);
            assertTrue(online.add("room", "ann"));
            assertFalse(online.add("room", "ann"));
            online.add("room", "bob");
            assertEquals(Set.of("ann", "bob"), online.all("room"));
            assertEquals(2, online.size("room"));
            assertTrue(online.has("room", "ann"));
            assertTrue(online.remove("room", "ann"));
            assertFalse(online.has("room", "ann"));
            online.clear("room");
            assertEquals(Set.of(), online.all("room"));

            Rankings best = redis.rankings("best" + suffix, lifetime);
            best.put("game", "ann", 10);
            assertEquals(12.5, best.add("game", "ann", 2.5));
            best.add("game", "bob", 20);
            assertEquals(List.of(new Rankings.Ranked("bob", 20), new Rankings.Ranked("ann", 12.5)), best.top("game", 10));
            assertEquals(1, best.top("game", 1).size());
            assertEquals(List.of(), best.top("game", 0));
            assertEquals(OptionalLong.of(2), best.place("game", "ann"));
            assertEquals(OptionalLong.empty(), best.place("game", "carl"));
            assertEquals(12.5, best.score("game", "ann").orElseThrow());
            assertTrue(best.score("game", "carl").isEmpty());
            assertTrue(best.remove("game", "bob"));
            assertEquals(1, best.size("game"));
            best.clear("game");
            assertEquals(0, best.size("game"));
        }
    }

    @Test void aLockIsForOneAtATime() throws Exception {
        List<Locks> two = List.of(redis.locks("import", Duration.ofSeconds(10)), other.locks("import", Duration.ofSeconds(10)));
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        AtomicInteger done = new AtomicInteger();
        together(20, i -> assertTrue(two.get(i % 2).run("shop", Duration.ofSeconds(20), () -> {
            most.accumulateAndGet(inside.incrementAndGet(), Math::max);
            done.incrementAndGet();
            inside.decrementAndGet();
        })));
        assertEquals(1, most.get());
        assertEquals(20, done.get());
        assertTrue(two.getFirst().run("shop", () -> {
            assertFalse(two.getLast().run("shop", () -> done.incrementAndGet()));
            assertTrue(two.getLast().run("another", () -> done.incrementAndGet()));
        }));
        assertThrows(IllegalStateException.class, () -> two.getFirst().run("shop", () -> { throw new IllegalStateException(); }));
        assertTrue(two.getLast().run("shop", () -> { }), "given back after an error");
        assertEquals(21, done.get());
    }

    /** Whoever took longer does not free the lock of the next one. */
    @Test void aLockThatEndedIsNotFreedAgain() {
        Locks brief = redis.locks("brief", Duration.ofMillis(50));
        Locks next = other.locks("brief", Duration.ofMillis(50));
        AtomicInteger late = new AtomicInteger();
        brief.run("x", () -> {
            sleep(80);
            redis.run("SET", redis.key("brief:x"), "of another", "PX", 10_000);
            late.incrementAndGet();
        });
        assertEquals("of another", redis.run("GET", redis.key("brief:x")));
        assertFalse(next.run("x", late::incrementAndGet));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test void commandsOfOnesOwn() {
        assertEquals("OK", redis.run("SET", redis.key("a"), 1));
        assertNull(redis.run("GET", redis.key("none")));
        assertEquals(List.of(2L, "2"), redis.atomic(all -> {
            all.run("INCR", redis.key("a"));
            all.run("GET", redis.key("a"));
        }));
        assertEquals(List.of(), redis.atomic(all -> { }));
        assertThrows(RedisException.class, () -> redis.atomic(all -> {
            all.run("SET", redis.key("a"), 9);
            all.run("NOSUCH");
        }));
        assertEquals("2", redis.run("GET", redis.key("a")), "none of them");
        assertThrows(RedisException.class, () -> redis.run("LPUSH", redis.key("a"), "x"));
        assertEquals(3L, redis.script("return redis.call('INCR', KEYS[1])", List.of(redis.key("a"))));
        redis.run("SCRIPT", "FLUSH");
        assertEquals(4L, redis.script("return redis.call('INCR', KEYS[1])", List.of(redis.key("a"))));
        redis.check();
        assertNull(redis.forgetful());
    }

    @Test void aLargeValueIsRefusedBothWays() {
        assertThrows(IllegalArgumentException.class, () -> redis.run("SET", redis.key("big"), "x".repeat(1024 * 1024 + 1)));
        redis.run("SET", redis.key("big"), "x".repeat(1024 * 1024));
        redis.run("APPEND", redis.key("big"), "x");
        assertTrue(assertThrows(RedisException.class, () -> redis.run("GET", redis.key("big"))).getMessage().contains("redis.max-value"));
        assertEquals("OK", redis.run("SET", redis.key("a"), "b"));
    }

    @Test void theOthersChangesAreTold() throws Exception {
        var heard = new ConcurrentLinkedQueue<String>();
        redis.follow(redis.key("cache:"), heard::addAll, () -> heard.add("lost"));
        redis.run("PING");
        heard.clear();
        redis.run("SET", redis.key("cache:1"), "mine");
        other.run("SET", redis.key("cache:2"), "theirs");
        other.run("SET", redis.key("elsewhere"), "theirs");
        for (int i = 0; i < 200 && heard.isEmpty(); i++) Thread.sleep(10);
        assertEquals(List.of(redis.key("cache:2")), List.copyOf(heard));
        other.run("CLIENT", "KILL", "TYPE", "normal", "SKIPME", "yes");
        for (int i = 0; i < 200 && heard.size() < 2; i++) Thread.sleep(10);
        assertEquals("lost", List.copyOf(heard).getLast());
        redis.run("PING");
        other.run("SET", redis.key("cache:3"), "theirs");
        for (int i = 0; i < 200 && heard.size() < 3; i++) Thread.sleep(10);
        assertEquals(redis.key("cache:3"), List.copyOf(heard).getLast(), "on the new connection too");
    }

    @Test void waitingOnAConnectionOfItsOwn() throws Exception {
        try (var own = redis.waiting(); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Object> next = threads.submit(() -> own.call(Duration.ofSeconds(5), "BLPOP", redis.key("queue"), 5));
            assertEquals("PONG", redis.run("PING"), "nobody else waits");
            Thread.sleep(50);
            redis.run("RPUSH", redis.key("queue"), "x");
            assertEquals(List.of(redis.key("queue"), "x"), next.get());
            assertNull(own.call(Duration.ofMillis(50), "BLPOP", redis.key("queue"), 0.05));
            assertNotNull(own.call(Duration.ZERO, "PING"));
        }
    }
}
