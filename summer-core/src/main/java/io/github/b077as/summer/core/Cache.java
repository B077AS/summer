package io.github.b077as.summer.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * For generated code: what one {@link Cached} method returned.
 * <p>
 * A result may only be stored if nothing was forgotten since its load began. So each load leaves a mark in the map, which it later
 * replaces with the result; forgetting removes the mark. In Redis it is the same: a load writes a claim, and the result replaces that
 * claim or is not written at all.
 */
public final class Cache<T> {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.cache");
    private static final SecureRandom RANDOM = new SecureRandom();
    /** The load that this thread is in. */
    private static final ScopedValue<Loading> LOADING = ScopedValue.newInstance();

    /** How long a claim lasts. Whoever loads renews it, so it only ends early if that server dies. */
    private static final long CLAIM = 5000;
    private static final long RENEW = 1500;
    /** How long to wait for the load of another server before loading too. */
    private static final long PATIENCE = TimeUnit.SECONDS.toNanos(5);
    private static final int MANY = 1000;

    private static final class Entry {
        final Object value;
        final long ends;
        volatile long used;

        Entry(Object value, long ends, long now) {
            this.value = value;
            this.ends = ends;
            this.used = now;
        }
    }

    private static final class Loading {
        final Loading outer;
        final CountDownLatch done = new CountDownLatch(1);
        volatile Loading waitsFor;
        Object value;
        Throwable error;

        Loading(Loading outer) { this.outer = outer; }

        void finish(Object value, Throwable error) {
            this.value = value;
            this.error = error;
            done.countDown();
        }

        /** Whether it can only end after this one, or one around this, has. */
        boolean blockedBy(Loading own) {
            Loading at = this;
            for (int i = 0; at != null && i < 1000; i++, at = at.waitsFor) {
                for (Loading x = own; x != null; x = x.outer) if (x == at) return true;
            }
            return false;
        }

        void waitsFor(Loading other) {
            for (Loading x = this; x != null; x = x.outer) x.waitsFor = other;
        }
    }

    private final String name;
    private final long lifetime;
    private final int max;
    private final String shape;
    private final Function<Object, String> write;
    private final Function<String, Object> read;
    private final Caches caches;
    /** Why JSON would not bring it back as it was, or null. */
    private final String notShared;

    /** An {@link Entry} or a {@link Loading}, by the arguments. */
    private final Map<Object, Object> map = new ConcurrentHashMap<>();
    private final AtomicBoolean sweeping = new AtomicBoolean();
    /** Goes up when everything is forgotten. */
    private final AtomicLong generation = new AtomicLong();
    private final AtomicBoolean warned = new AtomicBoolean();

    // what could not be forgotten in Redis yet
    private final ReentrantLock lock = new ReentrantLock();
    private final Set<String> owed = new HashSet<>();
    private boolean owedAll;
    private volatile boolean owes;
    /** All is to be forgotten: set without the lock, which {@link #pay} holds while it waits for Redis. */
    private final AtomicBoolean primaryChanged = new AtomicBoolean();

    final LongAdder hits = new LongAdder();
    final LongAdder sharedHits = new LongAdder();
    final LongAdder loads = new LongAdder();

    Cache(Caches caches, String name, Duration lifetime, int max, String shape, String notShared, Function<Object, String> write, Function<String, Object> read) {
        this.caches = caches;
        this.name = name;
        this.lifetime = lifetime.toNanos();
        this.max = max;
        this.shape = shape;
        this.notShared = notShared;
        this.write = write;
        this.read = read;
    }

    String name() { return name; }

    String notShared() { return notShared; }

    int size() { return map.size(); }

    static boolean loading() { return LOADING.isBound(); }

    // ---------------------------------------------------------------- reading

    /** What {@code load} returned before for these arguments, or what it returns now. */
    @SuppressWarnings("unchecked")
    public T get(Callable<? extends T> load, Object... arguments) {
        if (caches.off()) return (T) run(load, null);
        CurrentTransaction tx = CurrentTransaction.get();
        // it may have changed what this is about
        if (tx != null && !tx.readOnly()) return (T) run(load, null);
        RedisLink redis = caches.redis();
        String text = redis == null ? null : text(arguments);
        Object key = redis == null ? key(arguments) : text;
        while (true) {
            Object there = map.get(key);
            long now = System.nanoTime();
            if (there instanceof Entry entry && entry.ends - now > 0) {
                if (now - entry.used > 1_000_000_000) entry.used = now;     // not on each call: many read the same one
                hits.increment();
                return (T) entry.value;
            }
            // what it sees can be older than what was forgotten a moment ago
            if (tx != null) return (T) run(load, null);
            Loading own = LOADING.isBound() ? LOADING.get() : null;
            if (there instanceof Loading other) {
                if (!waited(other, own)) return (T) run(load, null);
                if (other.error != null) throw Cache.<RuntimeException>unchecked(other.error);
                return (T) other.value;
            }
            Loading mine = new Loading(own);
            if (!(there == null ? map.putIfAbsent(key, mine) == null : map.replace(key, there, mine))) continue;
            return (T) load(redis, load, key, text, mine);
        }
    }

    /** False if waiting would never end, or was interrupted. */
    private static boolean waited(Loading other, Loading own) {
        if (own != null) own.waitsFor(other);
        try {
            if (own != null && other.blockedBy(own)) return false;
            other.done.await();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (own != null) own.waitsFor(null);
        }
    }

    private Object load(RedisLink redis, Callable<?> load, Object key, String text, Loading mine) {
        Object value = null;
        Throwable error = null;
        try {
            if (redis != null) {
                value = shared(redis, load, text, mine);
            } else {
                long before = generation.get();
                value = run(load, mine);
                keep(key, mine, value, lifetime, before);
            }
            return value;
        } catch (Throwable e) {
            error = e;
            throw Cache.<RuntimeException>unchecked(e);
        } finally {
            map.remove(key, mine);
            mine.finish(value, error);
        }
    }

    /** @param mine what stands in the map for this load: forgetting takes it away */
    private void keep(Object key, Object mine, Object value, long lasts, long before) {
        if (nothing(value) || lasts <= 0) return;
        long now = System.nanoTime();
        Entry entry = new Entry(value, now + lasts, now);
        if (!map.replace(key, mine, entry)) return;     // forgotten meanwhile
        if (generation.get() != before) map.remove(key, entry);
        else if (map.size() > max) sweep(now);
    }

    private static boolean nothing(Object value) { return value == null || value instanceof Optional<?> o && o.isEmpty(); }

    private Object run(Callable<?> load, Loading as) {
        loads.increment();
        Loading loading = as != null ? as : new Loading(LOADING.isBound() ? LOADING.get() : null);
        try {
            return ScopedValue.where(LOADING, loading).<Object, Exception>call(load::call);
        } catch (Exception e) {
            throw Cache.<RuntimeException>unchecked(e);
        }
    }

    /** The method says what it throws; this only passes it on. */
    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E unchecked(Throwable e) throws E { throw (E) e; }

    /** What is over goes first, then what was not used for the longest time, until a tenth is free. */
    private void sweep(long now) {
        if (!sweeping.compareAndSet(false, true)) return;
        try {
            map.values().removeIf(x -> x instanceof Entry e && e.ends - now <= 0);
            int spare = map.size() - (max - max / 10);
            if (spare <= 0) return;
            long[] ages = map.values().stream().mapToLong(x -> x instanceof Entry e ? now - e.used : -1).filter(age -> age >= 0).sorted().toArray();
            if (ages.length == 0) return;
            long oldest = ages[Math.max(0, ages.length - spare)];
            int left = spare;
            for (var each = map.values().iterator(); each.hasNext() && left > 0; ) {
                if (each.next() instanceof Entry e && now - e.used >= oldest) {
                    each.remove();
                    left--;
                }
            }
        } finally {
            sweeping.set(false);
        }
    }

    // ---------------------------------------------------------------- forgetting

    /** Forgets the result for these arguments: once the transaction at hand has ended, or now. */
    public void forget(Object... arguments) {
        if (caches.off()) return;
        // made now: a list could be changed before the transaction ends
        Object key = caches.redis() == null ? key(arguments) : text(arguments);
        whenDone(() -> forgetNow(key));
    }

    /**
     * For generated code, after a {@link Forgets} method.
     *
     * @param failed what it ended with, or null. It is not replaced by what goes wrong here
     */
    public static void forgetting(Throwable failed, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            if (failed == null) throw e;
            failed.addSuppressed(e);
        }
    }

    public void forgetAll() {
        if (!caches.off()) whenDone(this::forgetAllNow);
    }

    /**
     * Now, or once the transaction at hand has ended: before what waits for its commit, such as the listeners of its events, so that
     * those read what is new. Also if it did not commit: a commit that broke off may have been carried out.
     */
    private void whenDone(Runnable forget) {
        CurrentTransaction tx = CurrentTransaction.get();
        if (tx == null) forget.run();
        else tx.onEnd(this, kept -> forget.run());
    }

    private void forgetNow(Object key) {
        RedisLink redis = caches.redis();
        if (redis == null) {
            map.remove(key);
            return;
        }
        String text = (String) key;
        map.remove(text);
        try {
            redis.call("DEL", at(redis, text));
        } catch (RedisLink.Failure e) {
            owe(text);
        }
        map.remove(text);       // stored between the two, and Redis does not tell us what we do ourselves
    }

    private void forgetAllNow() {
        empty();
        RedisLink redis = caches.redis();
        if (redis == null) return;
        try {
            epoch(redis);
        } catch (RedisLink.Failure e) {
            owe(null);
        }
        empty();
    }

    /** What is here, not what is in Redis. */
    void empty() {
        generation.incrementAndGet();
        map.clear();
    }

    /** Another server changed it. */
    void changed(String text) { map.remove(text); }

    // ---------------------------------------------------------------- in Redis

    /*
     * summer:cache:<method>              the epoch: a random text. Another one means that all was forgotten
     * summer:cache:<method>:<arguments>  "<epoch> <shape> <json>", or "?<epoch> <random>" while a server loads it
     */

    private String at(RedisLink redis, String text) { return redis.key(Caches.PREFIX + name + ":" + text); }

    private String epochAt(RedisLink redis) { return redis.key(Caches.PREFIX + name); }

    private long millis() { return Math.max(1, lifetime / 1_000_000); }

    /** Without an epoch nothing counts, so it may be lost, but it should outlast what was stored with it. */
    private long epochMillis() { return 2 * millis() + 86_400_000; }

    private void epoch(RedisLink redis) { redis.call("SET", epochAt(redis), random(), "PX", epochMillis()); }

    private static String random() {
        byte[] out = new byte[8];
        RANDOM.nextBytes(out);
        return HexFormat.of().formatHex(out);
    }

    private Object shared(RedisLink redis, Callable<?> load, String text, Loading mine) {
        String at = at(redis, text);
        String claim;
        long before;
        try {
            pay(redis);
            long until = System.nanoTime() + PATIENCE;
            long pause = 2;
            while (true) {
                before = generation.get();
                map.putIfAbsent(text, mine);        // before asking: a change after the answer removes it
                List<Object> found = redis.together(List.of(new Object[] {"PTTL", at}, new Object[] {"GET", at}, new Object[] {"GET", epochAt(redis)},
                        new Object[] {"PTTL", epochAt(redis)}));
                String epoch = (String) found.get(2);
                if (epoch == null) {
                    redis.call("SET", epochAt(redis), random(), "NX", "PX", epochMillis());
                    continue;
                }
                // seldom: the other servers drop what they have when it is touched
                if ((Long) found.get(3) < epochMillis() / 2) redis.call("PEXPIRE", epochAt(redis), epochMillis());
                String there = (String) found.get(1);
                String head = epoch + " " + shape + " ";
                if (there != null && there.startsWith(head)) {
                    Object value = readable(there.substring(head.length()));
                    if (value != null) {
                        sharedHits.increment();
                        keep(text, mine, value, TimeUnit.MILLISECONDS.toNanos((Long) found.getFirst()), before);
                        return value;
                    }
                }
                if (there != null && there.startsWith("?" + epoch + " ")) {     // another server is at it
                    if (System.nanoTime() - until > 0) return run(load, mine);
                    try {
                        Thread.sleep(pause);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return run(load, mine);
                    }
                    pause = Math.min(50, pause * 2);
                    continue;
                }
                claim = "?" + epoch + " " + random();
                Object claimed = there == null ? redis.call("SET", at, claim, "NX", "PX", CLAIM) : redis.call("SET", at, claim, "IFEQ", there, "PX", CLAIM);
                if (claimed != null) break;
            }
        } catch (RedisLink.Failure away) {
            return run(load, mine);
        }
        return claimed(redis, load, text, at, claim, mine);
    }

    /** Loads it for everybody. */
    private Object claimed(RedisLink redis, Callable<?> load, String text, String at, String claim, Loading mine) {
        Object value;
        String json = null;
        Thread renewing = Thread.ofVirtual().name("summer-cache-claim").start(() -> renew(redis, at, claim));
        long before = generation.get();
        try {
            value = run(load, mine);
            if (!nothing(value)) json = json(value);
        } finally {
            renewing.interrupt();
            if (json == null) unclaim(redis, at, claim);
        }
        if (json == null) return value;
        // If something took the mark away, it may have been a forget: who asks now must not wait for what was loaded before it, and gets
        // something that only holds the place
        Object place = new Object();
        try {
            Object held = map.putIfAbsent(text, place) == null ? place : mine;
            String epoch = claim.substring(1, claim.indexOf(' '));
            if (redis.call("SET", at, epoch + " " + shape + " " + json, "IFEQ", claim, "PX", millis()) != null) keep(text, held, value, lifetime, before);
        } catch (RedisLink.Failure e) {
            // the claim ends by itself
        } catch (IllegalArgumentException tooLarge) {
            unclaim(redis, at, claim);
            warn(tooLarge.getMessage());
        } finally {
            map.remove(text, place);
        }
        return value;
    }

    private static void renew(RedisLink redis, String at, String claim) {
        try {
            do Thread.sleep(RENEW);
            while (redis.call("SET", at, claim, "IFEQ", claim, "PX", CLAIM) != null);
        } catch (InterruptedException | RuntimeException e) {
            // it is loaded, or Redis is away
        }
    }

    private static void unclaim(RedisLink redis, String at, String claim) {
        try {
            redis.call("DELEX", at, "IFEQ", claim);
        } catch (RedisLink.Failure e) {
            // it ends by itself
        }
    }

    private String json(Object value) {
        try {
            return write.apply(value instanceof Optional<?> o ? o.get() : value);
        } catch (RuntimeException | StackOverflowError e) {
            warn("it cannot be written as JSON (" + e.getClass().getSimpleName() + ")");
            return null;
        }
    }

    private void warn(String why) {
        if (warned.compareAndSet(false, true)) LOG.log(System.Logger.Level.WARNING, "what " + name + " returns is not always cached: " + why);
    }

    /** Null if it cannot be read. */
    private Object readable(String json) {
        try {
            return read.apply(json);
        } catch (RuntimeException | StackOverflowError e) {
            warn("it cannot be read back from its JSON (" + e.getClass().getSimpleName() + ")");
            return null;
        }
    }

    // ---------------------------------------------------------------- what Redis has not been told yet

    /** @param text null for everything */
    private void owe(String text) {
        lock.lock();
        try {
            if (text == null || owed.size() >= MANY) {
                owedAll = true;
                owed.clear();
            } else if (!owedAll) {
                owed.add(text);
            }
            owes = true;
        } finally {
            lock.unlock();
        }
        caches.owing();
    }

    /** Has all of it forgotten before the next one is read. It never waits: the new connection to Redis waits for this. */
    void forgetLater() {
        primaryChanged.set(true);
        empty();
    }

    boolean owes() { return owes || primaryChanged.get(); }

    /** Forgets in Redis what could not be forgotten while it was away. Nothing is read from there before that. */
    void pay(RedisLink redis) {
        if (!owes()) return;
        lock.lock();
        try {
            if (!owes()) return;
            owes = true;                // before the next line: who asks in between must wait here
            if (primaryChanged.getAndSet(false)) {
                owedAll = true;
                owed.clear();
            }
            if (owedAll) {
                epoch(redis);
                empty();
            } else {
                List<Object[]> forget = new ArrayList<>(owed.size());
                // one command for each: in a Redis Cluster the keys are on different servers
                for (String text : owed) forget.add(new Object[] {"DEL", at(redis, text)});
                redis.together(forget);
                owed.forEach(map::remove);      // stored since: Redis does not tell us what we do ourselves
            }
            owed.clear();
            owedAll = false;
            owes = false;
        } finally {
            lock.unlock();
        }
    }

    // ---------------------------------------------------------------- arguments

    /** Of a list the text: the caller may change it later. */
    private static Object key(Object[] arguments) {
        for (Object a : arguments) if (a instanceof List || a instanceof Optional) return text(arguments);
        return arguments.length == 1 && arguments[0] != null ? arguments[0] : Arrays.asList(arguments.clone());
    }

    /** The same text for the same arguments, on every server, and never for others. */
    static String text(Object[] arguments) {
        StringBuilder out = new StringBuilder(32);
        for (int i = 0; i < arguments.length; i++) {
            if (i > 0) out.append(',');
            text(out, arguments[i]);
        }
        if (out.length() <= 200) return out.toString();
        try {
            return "#" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void text(StringBuilder out, Object value) {
        switch (value) {
            case null -> out.append('~');
            case String text -> quoted(out, text);
            case Character c -> quoted(out, c.toString());
            case Enum<?> e -> out.append(e.name());
            case Optional<?> o -> {
                out.append('(');
                if (o.isPresent()) text(out, o.get());
                out.append(')');
            }
            case List<?> list -> {
                out.append('[');
                for (int i = 0; i < list.size(); i++) {
                    if (i > 0) out.append(',');
                    text(out, list.get(i));
                }
                out.append(']');
            }
            default -> out.append(value);       // numbers, dates and the like: the build lets nothing else through
        }
    }

    private static void quoted(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean pair = Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1));
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (pair) {
                out.append(c).append(text.charAt(++i));
            } else if (c < 32 || Character.isSurrogate(c)) {
                out.append("\\u").append(HexFormat.of().toHexDigits(c));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }
}
