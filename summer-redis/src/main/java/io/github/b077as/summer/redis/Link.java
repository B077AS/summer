package io.github.b077as.summer.redis;

import io.github.b077as.summer.core.RedisLink;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Keeps the shared {@link Line} open. When it breaks, what has not been sent waits for the next one, for {@code redis.timeout} at
 * most. While Redis stays away nobody waits: each command fails at once.
 */
final class Link implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.redis");
    private static final byte[] PING = Command.encode(16, "PING");
    private static final long QUIET = TimeUnit.SECONDS.toNanos(20);
    /** With copies here that the server has to say are old. */
    private static final long QUIET_FOLLOWED = TimeUnit.SECONDS.toNanos(5);
    private static final long LONGEST_PAUSE = 2000;

    private record Follower(String prefix, Consumer<List<String>> changed, Runnable lost) { }

    private final Address address;
    private final SSLSocketFactory tls;
    private final long timeout;
    private final int longest;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private volatile Line line;
    private volatile boolean closed;
    private boolean connecting;
    /** Since when there is none. */
    private long downSince = System.nanoTime();
    private Throwable lastError;
    private boolean told;
    private volatile Follower follower;
    private Thread watch;
    private final List<Thread> threads = new ArrayList<>();

    final LongAdder calls = new LongAdder();
    final LongAdder failures = new LongAdder();
    final LongAdder connections = new LongAdder();

    Link(Address address, SSLSocketFactory tls, Duration timeout, int longest) {
        this.address = address;
        this.tls = tls;
        this.timeout = timeout.toNanos();
        this.longest = longest;
    }

    long timeout() { return timeout; }

    int longest() { return longest; }

    long waiting() {
        Line now = line;
        return now == null ? 0 : now.waiting();
    }

    boolean connected() {
        Line now = line;
        return now != null && now.open();
    }

    // ---------------------------------------------------------------- asking

    /** Answers as they came, the errors among them included. */
    Object[] ask(byte[] command, int answers) {
        calls.increment();
        try {
            long deadline = System.nanoTime() + timeout;
            while (true) {
                Line now = current(deadline);
                try {
                    Object[] got = now.ask(command, answers, deadline);
                    // the server was made a replica: its name may lead to the new one by now
                    if (got[0] instanceof Answers.Refused refused && refused.text().startsWith("READONLY")) now.fail(new IOException("the server is a replica now"));
                    return got;
                } catch (Line.NotSent again) {
                    // over the next one
                }
            }
        } catch (RuntimeException e) {
            failures.increment();
            throw e;
        }
    }

    Object one(Object... command) { return Answers.text(ask(Command.encode(longest, command), 1)[0]); }

    private Line current(long deadline) {
        Line now = line;
        if (now != null && now.open()) return now;
        lock.lock();
        try {
            while (true) {
                if (closed) throw new RedisException("the application is closing: Redis takes no more commands");
                now = line;
                if (now != null && now.open()) return now;
                connect();
                long left = Math.min(deadline, downSince + timeout) - System.nanoTime();
                if (left <= 0) throw new RedisException("Redis (" + address + ") cannot be reached" + reason(lastError), lastError);
                try {
                    changed.awaitNanos(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RedisException("interrupted while waiting for a connection to Redis");
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private static String reason(Throwable e) { return e == null || e.getMessage() == null ? "" : ": " + e.getMessage(); }

    // ---------------------------------------------------------------- connecting

    /** At the start: one attempt, and what is wrong with it. */
    void first() {
        lock.lock();
        try {
            if (closed || line != null && line.open()) return;
        } finally {
            lock.unlock();
        }
        try {
            opened(open());
        } catch (IOException | RuntimeException e) {
            throw new RedisException("cannot connect to Redis at " + address + reason(e), e);
        }
    }

    /** With the lock: has somebody connect, if nobody does. */
    private void connect() {
        if (connecting || closed) return;
        connecting = true;
        start("summer-redis-connect", () -> {
            int failed = 0;
            while (!closed) {
                try {
                    opened(open());
                    return;
                } catch (Throwable e) {
                    boolean first;
                    lock.lock();
                    try {
                        lastError = e;
                        first = !told;
                        told = true;
                    } finally {
                        lock.unlock();
                    }
                    if (first && !closed) LOG.log(System.Logger.Level.WARNING, "Redis (" + address + ") cannot be reached, trying again" + reason(e));
                    try {
                        long pause = Math.min(LONGEST_PAUSE, 50L << Math.min(failed++, 6));
                        Thread.sleep(ThreadLocalRandom.current().nextLong(pause / 2, pause + 1));       // servers that lost it together come back one by one
                    } catch (InterruptedException closing) {
                        // closed says so
                    }
                }
            }
        });
    }

    private void start(String name, Runnable work) {
        Thread thread = Thread.ofVirtual().name(name).unstarted(work);
        threads.removeIf(t -> !t.isAlive());
        threads.add(thread);
        thread.start();
    }

    private void opened(Line fresh) {
        boolean back;
        lock.lock();
        try {
            connecting = false;
            if (closed || line != null && line.open()) {        // two at the start
                fresh.fail(new IOException("not needed"));
                return;
            }
            line = fresh;
            fresh.watched = true;
            connections.increment();
            back = told;
            told = false;
            lastError = null;
            if (watch == null) {
                start("summer-redis-watch", this::watch);
                watch = threads.getLast();
            }
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        Follower follows = follower;
        if (follows != null && !fresh.followed) tell(fresh, follows);      // it came while this one was being opened
        if (!fresh.open()) ended(fresh);        // before it was the current one
        if (back) LOG.log(System.Logger.Level.INFO, "Redis (" + address + ") is back");
    }

    /** That line is over. */
    private void ended(Line which) {
        boolean ours;
        lock.lock();
        try {
            ours = line == which && which != null;
            if (ours) {
                line = null;
                downSince = System.nanoTime();
                lastError = which.why();
                if (!closed) connect();
            }
        } finally {
            lock.unlock();
        }
        if (!ours) return;
        Follower follows = follower;
        if (follows != null) follows.lost.run();
        if (!closed) LOG.log(System.Logger.Level.INFO, "the connection to Redis (" + address + ") ended" + reason(which.why()));
    }

    private void watch() {
        long pause = Math.clamp(timeout / 20 / 1_000_000, 5, 100);
        while (!closed) {
            try {
                Thread.sleep(pause);
            } catch (InterruptedException e) {
                continue;       // closed says so
            }
            try {
                Line now = line;
                if (now != null) now.check(follower == null ? QUIET : QUIET_FOLLOWED, PING);
            } catch (Throwable e) {     // an Error too: everybody relies on this thread
                LOG.log(System.Logger.Level.ERROR, "looking after the connection to Redis failed", e);
            }
        }
    }

    /** A connection that is ready: logged in, the right server, the right database. */
    private Line open() throws IOException {
        Line[] self = new Line[1];
        Line fresh = raw("summer-redis-read", this::pushed, () -> ended(self[0]));
        self[0] = fresh;
        boolean ready = false;
        try {
            greet(fresh);
            Follower follows = follower;
            if (follows != null) follow(fresh, follows);
            ready = true;
            return fresh;
        } finally {
            if (!ready) fresh.fail(new IOException("not ready"));
        }
    }

    private Line raw(String name, Consumer<List<Object>> pushed, Runnable ended) throws IOException {
        Socket tcp = new Socket();
        Socket socket = tcp;
        boolean ready = false;
        int millis = (int) Math.max(1, timeout / 1_000_000);
        try {
            tcp.connect(new InetSocketAddress(address.host(), address.port()), millis);
            tcp.setTcpNoDelay(true);
            tcp.setKeepAlive(true);
            if (address.tls()) {
                tcp.setSoTimeout(millis);
                SSLSocket secure = (SSLSocket) tls.createSocket(tcp, address.host(), address.port(), true);
                SSLParameters parameters = secure.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");     // the certificate has to be this host's
                parameters.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
                secure.setSSLParameters(parameters);
                secure.startHandshake();
                tcp.setSoTimeout(0);
                socket = secure;
            }
            Line line = new Line(tcp, socket, longest, timeout, pushed, ended, name);
            ready = true;
            return line;
        } catch (java.net.UnknownHostException e) {
            throw new IOException("there is no host " + address.host(), e);
        } finally {
            if (!ready) tcp.close();
        }
    }

    private Object ask(Line line, Object... command) throws IOException {
        try {
            Object answer = line.ask(Command.encode(longest, command), 1, System.nanoTime() + timeout)[0];
            if (answer instanceof Answers.Refused refused) throw Answers.error(refused);
            return Answers.text(answer);
        } catch (Line.NotSent e) {
            throw over(line);
        } catch (RedisException e) {
            if (e.getCause() != null && !line.open()) throw over(line);
            throw e;
        }
    }

    /** Nothing was asked for yet but to begin: what counts is why it ended. */
    private static IOException over(Line line) {
        Throwable why = line.why();
        return why instanceof IOException e ? e : new IOException("the server closed the connection", why);
    }

    private void greet(Line line) throws IOException {
        Object hello;
        try {
            hello = address.password().isEmpty() ? ask(line, "HELLO", 3)
                    : ask(line, "HELLO", 3, "AUTH", address.user().isEmpty() ? "default" : address.user(), address.password());
        } catch (RedisException e) {
            String said = String.valueOf(e.getMessage());
            if (said.contains("NOAUTH")) throw new RedisException("it asks for a password: set redis.password");
            if (said.contains("WRONGPASS")) throw new RedisException("it does not accept redis.user and redis.password");
            throw e;
        }
        if (!(hello instanceof Map<?, ?> about)) throw new IOException("the server does not greet as Redis does");
        supported(String.valueOf(about.get("server")), String.valueOf(about.get("version")));
        if ("cluster".equals(about.get("mode"))) throw new RedisException("it is part of a Redis Cluster, which summer-redis does not work with yet");
        if ("sentinel".equals(about.get("mode"))) throw new RedisException("this is Sentinel, not Redis itself: redis.url is the address of the server");
        if (!"master".equals(about.get("role"))) throw new RedisException("it is a replica, which takes no changes: redis.url is the address of the primary");
        if (address.database() != 0) ask(line, "SELECT", address.database());
    }

    /** The commands that everything here is built on came with these versions. */
    static void supported(String server, String version) {
        boolean valkey = server.equalsIgnoreCase("valkey");
        int[] least = valkey ? new int[] {9, 2} : new int[] {8, 4};
        String[] parts = version.split("\\.");
        int major = parts.length > 0 && parts[0].matches("\\d{1,5}") ? Integer.parseInt(parts[0]) : 0;
        int minor = parts.length > 1 && parts[1].matches("\\d{1,5}") ? Integer.parseInt(parts[1]) : 0;
        if ((valkey || server.equalsIgnoreCase("redis")) && (major > least[0] || major == least[0] && minor >= least[1])) return;
        String name = server.replaceAll("[^A-Za-z0-9 ._-]", "?") + " " + version.replaceAll("[^A-Za-z0-9 ._-]", "?");
        throw new RedisException("it is " + name + ". Summer needs Redis 8.4 or newer, or Valkey 9.2 or newer");
    }

    // ---------------------------------------------------------------- being told

    void follow(String prefix, Consumer<List<String>> changed, Runnable lost) {
        Line now;
        lock.lock();
        try {
            if (follower != null) throw new IllegalStateException("somebody follows this Redis already");
            follower = new Follower(prefix, changed, lost);
            now = line;
        } finally {
            lock.unlock();
        }
        if (now != null && now.open()) tell(now, follower);     // or the next one begins with it
    }

    private void tell(Line line, Follower follows) {
        try {
            follow(line, follows);
            follows.lost.run();
        } catch (IOException | RuntimeException e) {
            line.fail(e);
        }
    }

    private void follow(Line line, Follower follows) throws IOException {
        ask(line, "CLIENT", "TRACKING", "ON", "BCAST", "PREFIX", follows.prefix, "NOLOOP");
        line.followed = true;
    }

    private void pushed(List<Object> message) {
        Follower follows = follower;
        if (follows == null || message.size() < 2 || !"invalidate".equals(Answers.text(message.getFirst()))) return;
        if (!(message.get(1) instanceof List<?> keys)) {        // null: the whole database was emptied
            follows.lost.run();
            return;
        }
        List<String> names = new ArrayList<>(keys.size());
        for (Object key : keys) names.add(String.valueOf(Answers.text(key)));
        follows.changed.accept(names);
    }

    // ---------------------------------------------------------------- waiting

    RedisLink.Waiting waiting(java.util.Set<RedisLink.Waiting> all) {
        return new RedisLink.Waiting() {
            private volatile Line own;
            private volatile boolean over;

            @Override public Object call(Duration longestWait, Object... command) {
                Line now = own;
                try {
                    if (now == null || !now.open()) {
                        if (over || closed) throw new RedisException("this connection to Redis is closed");
                        now = raw("summer-redis-wait", message -> { }, () -> { });
                        own = now;
                        greet(now);
                    }
                    if (over) throw new RedisException("this connection to Redis is closed");
                    Object answer = now.ask(Command.encode(longest, command), 1, System.nanoTime() + longestWait.toNanos() + timeout)[0];
                    if (answer instanceof Answers.Refused refused) throw Answers.error(refused);
                    return Answers.text(answer);
                } catch (IOException | Line.NotSent e) {
                    drop(e);
                    throw new RedisException("cannot reach Redis at " + address + reason(e), e);
                } catch (RedisException e) {
                    drop(e);
                    throw e;
                } finally {
                    if (over) drop(new IOException("closed"));
                }
            }

            private void drop(Throwable why) {
                Line now = own;
                own = null;
                if (now != null) now.fail(why);
            }

            @Override public void close() {
                over = true;
                all.remove(this);
                drop(new IOException("closed"));
            }
        };
    }

    @Override public void close() {
        Line now;
        List<Thread> running;
        lock.lock();
        try {
            closed = true;
            now = line;
            running = List.copyOf(threads);
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        if (now != null) now.fail(new IOException("the application is closing"));
        running.forEach(Thread::interrupt);
    }
}
