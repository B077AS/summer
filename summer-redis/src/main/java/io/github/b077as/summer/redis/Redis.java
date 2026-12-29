package io.github.b077as.summer.redis;

import io.github.b077as.json.TypeRef;
import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Converters;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.HealthCheck;
import io.github.b077as.summer.core.Measured;
import io.github.b077as.summer.core.Metrics;
import io.github.b077as.summer.core.RedisLink;
import io.github.b077as.summer.core.Start;
import io.github.b077as.summer.core.Stop;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Redis or Valkey: {@code @Use(Redis.class)}, and {@code redis.url}. What an application keeps there is declared once, with a
 * name, a type and how long it lasts:
 *
 * <pre>{@code
 * @Component
 * public class Carts {
 *     private final Values<Cart> carts;
 *
 *     public Carts(Redis redis) {
 *         this.carts = redis.values("cart", Cart.class, Duration.ofDays(7));
 *     }
 * }
 * }</pre>
 *
 * In the same way there are {@link #counters}, {@link #sets}, {@link #rankings} and {@link #locks}. Everything else is a
 * command: {@link #run}. All threads share one connection, and commands that come together are sent together. For more than one
 * server, {@link RedisServers}.
 * <p>
 * With {@code redis.url=redis-sentinel://host,host,host/name} it follows the primary that Redis Sentinel names.
 * <p>
 * Redis takes no part in a transaction ({@code @Tx}): what is done here stays done. {@code Transaction.afterCommit} waits for the
 * commit.
 */
@Component
public final class Redis implements RedisLink, HealthCheck, Measured, AutoCloseable {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.redis");
    /** For what is to stay until it is removed. */
    public static final Duration FOREVER = Duration.ofSeconds(Long.MAX_VALUE);

    private final Link link;
    private final String prefix;
    private final Map<String, String> names = new ConcurrentHashMap<>();
    private final Map<String, String> scripts = new ConcurrentHashMap<>();
    private final Set<Waiting> waiting = ConcurrentHashMap.newKeySet();
    /** So that threads of one server that change one key do not get into each other's way. */
    private final ReentrantLock[] turns = new ReentrantLock[64];
    private final Set<String> lasting = new java.util.concurrent.ConcurrentSkipListSet<>();
    private String server = "main";
    private volatile Metrics.Timer timer;

    public Redis(@Config("redis.url") String url, @Config("redis.user") @Default("") String user, @Config("redis.password") @Default("") String password,
                 @Config("redis.timeout") @Default("2s") Duration timeout, @Config("redis.prefix") @Default("") String prefix,
                 @Config("redis.max-value") @Default("1MB") String maxValue,
                 @Config("redis.trust-certificates") @Default("") String trust,
                 @Config("redis.allow-plaintext") @Default("false") boolean allowPlaintext,
                 @Config("redis.sentinel.user") @Default("") String sentinelUser,
                 @Config("redis.sentinel.password") @Default("") String sentinelPassword) {
        Target target = Target.of(url, user, password, sentinelUser, sentinelPassword);
        for (Address address : target.sentinel() ? target.sentinels() : List.of(target.server())) {
            // the password of Redis goes to where the Sentinels are, or further
            String sent = address.password().isEmpty() ? target.server().password() : address.password();
            if (!address.tls() && !sent.isEmpty() && !address.here() && !allowPlaintext) {
                throw new IllegalArgumentException("redis.url: the password would go to another machine unencrypted. Use "
                        + (target.sentinel() ? "rediss-sentinel://" : "rediss://") + ", or set redis.allow-plaintext=true if nobody else can listen on that network");
            }
        }
        if (timeout.toMillis() < 10 || timeout.toMinutes() > 10) throw new IllegalArgumentException("redis.timeout: from 10ms to 10m");
        long longest;
        try {
            longest = Converters.SIZE.parse().apply(maxValue);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("redis.max-value is " + Converters.SIZE.expected());
        }
        // a shared event takes up to 192 KB
        if (longest < 256 * 1024 || longest > Answers.LARGEST) throw new IllegalArgumentException("redis.max-value: from 256KB to 64MB");
        this.prefix = prefix;
        Command.utf8(prefix);
        this.link = new Link(target, target.server().tls() ? sockets(trust) : null, timeout, (int) longest, allowPlaintext);
        for (int i = 0; i < turns.length; i++) turns[i] = new ReentrantLock();
    }

    /** For code that does not use the container. */
    public static Redis at(String url) {
        Redis redis = new Redis(url, "", "", Duration.ofSeconds(2), "", "1MB", "", false, "", "");
        boolean ready = false;
        try {
            redis.ready();
            ready = true;
            return redis;
        } finally {
            if (!ready) redis.close();
        }
    }

    static SSLSocketFactory sockets(String pem) {
        if (pem.isEmpty()) return (SSLSocketFactory) SSLSocketFactory.getDefault();
        try (InputStream in = Files.newInputStream(Path.of(pem))) {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int i = 0;
            for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(in)) store.setCertificateEntry("c" + i++, c);
            if (i == 0) throw new IllegalStateException("redis.trust-certificates: there is no certificate in " + pem);
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            return context.getSocketFactory();
        } catch (IOException e) {
            throw new IllegalStateException("redis.trust-certificates: cannot read " + pem, e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("redis.trust-certificates: " + pem + " holds no usable certificates", e);
        }
    }

    /** For the generated wiring: which of {@link RedisServers} this is. */
    public void server(String name) { server = name; }

    /** Connects, so that a wrong address or password shows at the start. */
    @Start public void ready() {
        link.first();
        String policy = lasting.isEmpty() ? null : forgetful();
        if (policy != null) {
            LOG.log(System.Logger.Level.WARNING, String.join(" and ", lasting) + ": when this Redis is full it drops what is there (maxmemory-policy " + policy
                    + "), and people are logged out or limits start again. Set the policy to noeviction, and keep caches on another server (@RedisServers)");
        }
    }

    // ---------------------------------------------------------------- what an application keeps

    /**
     * Values of one type, kept as JSON.
     *
     * @param name     what they are called in Redis: {@code cart} for {@code cart:17}
     * @param lifetime how long each lasts after it was last written, or {@link #FOREVER}
     */
    public <T> Values<T> values(String name, Class<T> type, Duration lifetime) { return new Values<>(this, named(name, "values of " + type.getName()), type, millis(lifetime)); }

    /** For a type with a type inside: {@code new TypeRef<List<Item>>() { }}. */
    public <T> Values<T> values(String name, TypeRef<T> type, Duration lifetime) {
        return new Values<>(this, named(name, "values of " + type.type().getTypeName()), type.type(), millis(lifetime));
    }

    /**
     * Numbers that go up and down.
     *
     * @param lifetime how long each lasts after it was first counted, or {@link #FOREVER}. Then it begins again at 0
     */
    public Counters counters(String name, Duration lifetime) { return new Counters(this, named(name, "counters"), millis(lifetime)); }

    /**
     * Sets of texts.
     *
     * @param lifetime how long each set lasts after something was last added to it, or {@link #FOREVER}
     */
    public Sets sets(String name, Duration lifetime) { return new Sets(this, named(name, "sets"), millis(lifetime)); }

    /**
     * Lists ordered by a score, such as the best players.
     *
     * @param lifetime how long each lasts after it was last changed, or {@link #FOREVER}
     */
    public Rankings rankings(String name, Duration lifetime) { return new Rankings(this, named(name, "rankings"), millis(lifetime)); }

    /**
     * Locks that count on all servers.
     *
     * @param longest after this time a lock is free again, even if whoever has it is not done: a server can die
     */
    public Locks locks(String name, Duration longest) {
        if (longest.equals(FOREVER)) throw new IllegalArgumentException("a lock for ever would stay if the server that has it dies");
        return new Locks(this, named(name, "locks"), millis(longest));
    }

    private String named(String name, String what) {
        if (!name.matches("[a-z][a-z0-9-]*") || name.equals("summer")) {
            throw new IllegalArgumentException("\"" + name + "\" is not a name for something in Redis: lower case letters, digits and -, and not summer");
        }
        String before = names.putIfAbsent(name, what);
        if (before != null && !before.equals(what)) throw new IllegalArgumentException("\"" + name + "\" is the name of " + before + " already, and cannot be that of " + what + " too");
        return key(name + ":");
    }

    /** 0 is for ever. */
    private static long millis(Duration lifetime) {
        if (lifetime.equals(FOREVER)) return 0;
        if (lifetime.toDays() > 36500 || lifetime.toMillis() < 1) throw new IllegalArgumentException("a lifetime is at least a millisecond and at most 100 years, or Redis.FOREVER");
        return lifetime.toMillis();
    }

    /** What stands for {@code key} in the name of what is kept. */
    static String text(Object key) {
        return switch (key) {
            case null -> throw new NullPointerException("the key is null");
            case String text -> text;
            case Integer _, Long _, Short _, Byte _, UUID _, Character _, Boolean _, TemporalAccessor _ -> key.toString();
            case Enum<?> e -> e.name();
            default -> throw new IllegalArgumentException("a key is a text, a whole number, a UUID, an enum or a date, not a " + key.getClass().getName());
        };
    }

    // ---------------------------------------------------------------- commands

    /**
     * Sends any command: {@code redis.run("GEOADD", redis.key("shops"), 9.19, 45.46, "milan")}. Each argument arrives as it is, so
     * what a user typed cannot become a command. The answer is a {@code String}, {@code Long}, {@code Double}, {@code Boolean}, {@code List},
     * {@code Map} or null.
     * <p>
     * Commands that wait ({@code BLPOP}) or change the connection ({@code SUBSCRIBE}, {@code SELECT}) are refused, because everybody
     * uses the same one.
     *
     * @throws RedisException if Redis refuses it, or cannot be reached
     */
    public Object run(Object... command) {
        Command.shared(command);
        return call(command);
    }

    /** Takes the commands of {@link Redis#atomic}. */
    public interface Batch {
        void run(Object... command);
    }

    /**
     * Commands of which others see all or nothing: they are sent when {@code work} is done, and nothing else happens in between.
     *
     * <pre>{@code
     * redis.atomic(all -> {
     *     all.run("DECR", redis.key("left"));
     *     all.run("RPUSH", redis.key("orders"), id);
     * });
     * }</pre>
     *
     * If one of them is refused although it is written correctly, such as an {@code INCR} of a text, the others are done.
     *
     * @return their answers, in their order
     */
    public List<Object> atomic(Consumer<Batch> work) {
        List<Object[]> commands = new ArrayList<>();
        commands.add(new Object[] {"MULTI"});
        work.accept(command -> {
            Command.shared(command);
            commands.add(command.clone());
        });
        if (commands.size() == 1) return List.of();
        commands.add(new Object[] {"EXEC"});
        Object[] answers = ask(Command.encode(link.longest(), commands), commands.size());
        for (Object answer : answers) if (answer instanceof Answers.Refused refused) throw Answers.error(refused);
        Object all = Answers.text(answers[answers.length - 1]);
        if (!(all instanceof List<?> list)) throw new RedisException("Redis did not carry out the commands");
        return new ArrayList<>(list);
    }

    /** The name with {@code redis.prefix} before it, for {@link #run}. What is declared with a name has it already. */
    @Override public String key(String name) { return prefix + name; }

    // ---------------------------------------------------------------- for modules

    @Override public Object call(Object... command) {
        Object answer = ask(Command.encode(link.longest(), command), 1)[0];
        if (answer instanceof Answers.Refused refused) throw Answers.error(refused);
        return Answers.text(answer);
    }

    private Object[] ask(byte[] commands, int answers) {
        Metrics.Timer timer = this.timer;
        if (timer == null) return link.ask(commands, answers);
        long start = System.nanoTime();
        try {
            return link.ask(commands, answers);
        } finally {
            timer.record(System.nanoTime() - start);
        }
    }

    @Override public List<Object> together(List<Object[]> commands) {
        if (commands.isEmpty()) return List.of();
        Object[] answers = ask(Command.encode(link.longest(), commands), commands.size());
        List<Object> out = new ArrayList<>(answers.length);
        for (Object answer : answers) out.add(Answers.text(answer));
        return out;
    }

    @Override public Object script(String lua, List<String> keys, Object... arguments) {
        String hash = scripts.computeIfAbsent(lua, Redis::sha1);
        Object[] command = new Object[3 + keys.size() + arguments.length];
        command[0] = "EVALSHA";
        command[1] = hash;
        command[2] = keys.size();
        for (int i = 0; i < keys.size(); i++) command[3 + i] = keys.get(i);
        System.arraycopy(arguments, 0, command, 3 + keys.size(), arguments.length);
        Object answer = ask(Command.encode(link.longest(), command), 1)[0];
        if (answer instanceof Answers.Refused refused && refused.text().startsWith("NOSCRIPT")) {       // it was not run: this server has not seen it yet
            command[0] = "EVAL";
            command[1] = lua;
            answer = ask(Command.encode(link.longest(), command), 1)[0];
        }
        if (answer instanceof Answers.Refused refused) throw Answers.error(refused);
        return Answers.text(answer);
    }

    /** What Redis calls a script by. It protects nothing. */
    private static String sha1(String script) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-1").digest(script.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override public Waiting waiting() {
        Waiting one = link.waiting(waiting);
        waiting.add(one);
        return one;
    }

    @Override public void follow(String prefix, Consumer<List<String>> changed, Runnable lost) { link.follow(prefix, changed, lost); }

    @Override public boolean connected() { return link.connected(); }

    @Override public void failedOver(Runnable then) { link.failedOver(then); }

    @Override public void lasting(String what) { lasting.add(what); }

    /** Why it may drop what is there, or null. */
    String forgetful() {
        try {
            String memory = String.valueOf(call("INFO", "memory"));
            String policy = field(memory, "maxmemory_policy:");
            return Set.of("", "0").contains(field(memory, "maxmemory:")) || Set.of("", "noeviction").contains(policy) ? null : policy;
        } catch (Failure e) {
            return null;        // not every user may ask
        }
    }

    private static String field(String info, String name) {
        return Arrays.stream(info.split("\r?\n")).filter(line -> line.startsWith(name)).map(line -> line.substring(name.length()).strip()).findFirst().orElse("");
    }

    long timeout() { return link.timeout(); }

    ReentrantLock turn(String key) {
        int hash = key.hashCode();
        return turns[(hash ^ hash >>> 16) & turns.length - 1];
    }

    // ---------------------------------------------------------------- being looked at

    @Override public String name() { return server.equals("main") ? "redis" : "redis-" + server; }

    @Override public void check() { call("PING"); }

    @Override public void measure(Metrics metrics) {
        metrics.describe("redis_failures_total", "commands without an answer: Redis was away or too slow");
        metrics.describe("redis_connections_total", "how often the shared connection was opened");
        metrics.describe("redis_primary_changes_total", "how often Sentinel named another primary");
        metrics.describe("redis_waiting", "commands whose answer has not come yet");
        metrics.counter("redis_failures", link.failures::sum, "server", server);
        metrics.counter("redis_connections", link.connections::sum, "server", server);
        metrics.counter("redis_primary_changes", link.moves::sum, "server", server);
        metrics.gauge("redis_waiting", link::waiting, "server", server);
        timer = metrics.timer("redis", "server", server);
    }

    @Stop @Override public void close() {
        List.copyOf(waiting).forEach(Waiting::close);
        link.close();
    }

}
