package io.github.b077as.summer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What needs a change to come at one exact moment, which a real Redis cannot be told to wait for. */
@Timeout(30)
class CacheTest {
    /** The few commands that {@link Cache} sends, on a map. */
    private static final class Fake implements RedisLink {
        final Map<String, String> data = new ConcurrentHashMap<>();
        /** Run once, when a loaded result is about to be written. */
        final AtomicReference<Runnable> beforeKept = new AtomicReference<>();

        @Override public String key(String name) { return name; }

        @Override public Object call(Object... command) {
            String key = (String) command[1];
            switch ((String) command[0]) {
                case "SET" -> {
                    String value = (String) command[2];
                    boolean compare = "IFEQ".equals(command[3]);
                    if (compare && !value.startsWith("?")) {
                        Runnable then = beforeKept.getAndSet(null);
                        if (then != null) then.run();
                    }
                    if ("NX".equals(command[3]) && data.containsKey(key) || compare && !command[4].equals(data.get(key))) return null;
                    data.put(key, value);
                    return "OK";
                }
                case "DEL" -> {
                    return data.remove(key) == null ? 0L : 1L;
                }
                default -> throw new AssertionError(command[0]);
            }
        }

        @Override public List<Object> together(List<Object[]> commands) {
            return commands.stream().map(command -> {
                String there = data.get((String) command[1]);
                if (command[0].equals("GET")) return (Object) there;
                return there == null ? -2L : 1_000_000_000L;
            }).toList();
        }

        @Override public void follow(String prefix, Consumer<List<String>> changed, Runnable lost) { }

        @Override public void failedOver(Runnable then) { }

        @Override public Object script(String lua, List<String> keys, Object... arguments) { throw new AssertionError(); }

        @Override public Waiting waiting() { throw new AssertionError(); }

        @Override public void scan(String pattern, Consumer<List<String>> found) { throw new AssertionError(); }

        @Override public boolean connected() { return true; }

        @Override public void lasting(String what) { }
    }

    @Test void whoAsksAfterAChangeDoesNotGetWhatWasLoadedBeforeIt() throws Exception {
        Fake redis = new Fake();
        Caches caches = new Caches();
        caches.open(redis);
        Cache<String> cache = new Cache<>(caches, "Shop.name", Duration.ofMinutes(1), 10, "s", null, value -> (String) value, json -> json);
        AtomicReference<String> stored = new AtomicReference<>("old");
        CompletableFuture<String> later = new CompletableFuture<>();
        redis.beforeKept.set(() -> {
            Thread after = Thread.ofVirtual().start(() -> later.complete(cache.get(stored::get, 1L)));
            try {
                after.join(Duration.ofSeconds(2));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        String first = cache.get(() -> {
            String read = stored.getAndSet("new");
            cache.forget(1L);
            return read;
        }, 1L);
        assertEquals("old", first);
        assertEquals("new", later.get(5, TimeUnit.SECONDS), "it asked after the change");
        assertEquals("new", cache.get(stored::get, 1L));
    }
}
