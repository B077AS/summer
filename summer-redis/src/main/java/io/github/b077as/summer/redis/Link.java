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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Keeps the shared {@link Line} open. When it breaks, what has not been sent waits for the next one, for {@code redis.timeout} at
 * most. While Redis stays away nobody waits: each command fails at once. With {@link Sentinels}, the next one leads to the primary
 * they name by then, and it is left as soon as they name another. A {@link Cluster} has one of these for each of its primaries.
 */
final class Link implements Backend {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.redis");
    private static final byte[] PING = Command.encode(16, "PING");
    private static final long QUIET = TimeUnit.SECONDS.toNanos(20);
    /** With copies here that the server has to say are old. */
    private static final long QUIET_FOLLOWED = TimeUnit.SECONDS.toNanos(5);
    private static final long LONGEST_PAUSE = 2000;
    /** The longest that commands wait for a replica to take over. Sentinel needs about a second. */
    private static final long LONGEST_HOLD = TimeUnit.MILLISECONDS.toNanos(1500);

    private record Follower(String prefix, Consumer<List<String>> changed, Runnable lost) { }

    private record Attempt(Socket socket, Address to, long epoch) { }

    private final Target target;
    private final Sentinels sentinels;
    private final boolean allowPlaintext;
    private final Runnable trouble;
    /** No longer a primary of the Cluster: what waits for a connection goes elsewhere, and none is opened. */
    private volatile boolean retired;
    private final SSLSocketFactory tls;
    private final long timeout;
    private final int longest;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    /** Ends the pause between two attempts to connect. */
    private final Condition hurry = lock.newCondition();
    private boolean hurried;
    private volatile Line line;
    /** The attempt to connect to a primary that is under way, or null. */
    private volatile Attempt attempt;
    /** Until when nothing is sent, because the primary is being replaced, or 0. */
    private volatile long heldUntil;
    private volatile boolean closed;
    private boolean connecting;
    /** Since when there is none. */
    private long downSince = System.nanoTime();
    private Throwable lastError;
    private boolean told;
    private volatile Follower follower;
    private Thread watch;
    private final List<Thread> threads = new ArrayList<>();
    /** Where the shared line led last, or null. */
    private volatile Address at;
    /** The connections that wait for something. */
    private final Set<Line> own = ConcurrentHashMap.newKeySet();
    private final List<Runnable> failedOver = new CopyOnWriteArrayList<>();

    final LongAdder calls = new LongAdder();
    final LongAdder failures = new LongAdder();
    final LongAdder connections = new LongAdder();
    final LongAdder moves = new LongAdder();

    Link(Target target, SSLSocketFactory tls, Duration timeout, int longest, boolean allowPlaintext) { this(target, tls, timeout, longest, allowPlaintext, null); }

    /** @param trouble null, or for a server of a Cluster: called when it cannot be reached or the connection ends */
    Link(Target target, SSLSocketFactory tls, Duration timeout, int longest, boolean allowPlaintext, Runnable trouble) {
        this.trouble = trouble;
        this.target = target;
        this.tls = tls;
        this.timeout = timeout.toNanos();
        this.longest = longest;
        this.allowPlaintext = allowPlaintext;
        this.sentinels = !target.sentinel() ? null : new Sentinels(target.sentinels(), target.primary(), this.timeout,
                (to, thread, pushed) -> raw(to, thread, pushed, () -> { }), this::said, this::leaving);
    }

    @Override public long timeout() { return timeout; }

    @Override public long failures() { return failures.sum(); }

    @Override public long connections() { return connections.sum(); }

    @Override public long moves() { return moves.sum(); }

    int longest() { return longest; }

    @Override public long pending() {
        Line now = line;
        return now == null ? 0 : now.waiting();
    }

    @Override public boolean connected() {
        Line now = line;
        return now != null && now.open();
    }

    /** What it is called in a message. */
    private String server() {
        if (sentinels == null) return "at " + target.server();
        Address last = at;
        return "primary " + sentinels.name() + " (by Sentinel" + (last == null ? "" : ", last at " + last) + ")";
    }

    // ---------------------------------------------------------------- asking

    /** The command was not sent: this server is no longer the one for it. */
    static final class Elsewhere extends Exception {
        private static final long serialVersionUID = 1L;

        Elsewhere() { super(null, null, false, false); }
    }

    /** What {@link #submit} sent, to wait for. */
    static final class Sent {
        private Line line;
        private Line.Call call;
        private final byte[] command;
        private final int answers;
        private final long deadline;

        private Sent(byte[] command, int answers, long deadline) {
            this.command = command;
            this.answers = answers;
            this.deadline = deadline;
        }
    }

    /** Sends without waiting. Then {@link #await}, on the same thread. */
    Sent submit(byte[] command, int answers, long deadline) throws Elsewhere {
        Sent sent = new Sent(command, answers, deadline);
        if (heldUntil != 0) held(deadline);
        send(sent);
        return sent;
    }

    private void send(Sent sent) throws Elsewhere {
        while (true) {
            Line now = current(sent.deadline);
            try {
                sent.call = now.submit(sent.command, sent.answers, sent.deadline);
                sent.line = now;
                return;
            } catch (Line.NotSent again) {
                // over the next one
            }
        }
    }

    /** Answers as they came, the errors among them included. */
    Object[] await(Sent sent) throws Elsewhere {
        while (true) {
            try {
                Object[] got = sent.line.await(sent.call);
                // the server was made a replica: by now its name, or Sentinel, may lead to the new primary
                // any of them: in a block the first answer is that of MULTI, which a replica takes
                if (replica(got)) sent.line.fail(new IOException("the server is a replica now"));
                return got;
            } catch (Line.NotSent again) {
                send(sent);
            }
        }
    }

    private static boolean replica(Object[] answers) {
        for (Object each : answers) if (each instanceof Answers.Refused refused && refused.text().startsWith("READONLY")) return true;
        return false;
    }

    /** Sends commands as bytes and waits for their answers. */
    Object[] send(byte[] command, int answers, long deadline) throws Elsewhere { return await(submit(command, answers, deadline)); }

    private Object[] counted(byte[] command, int answers) {
        calls.increment();
        try {
            return send(command, answers, System.nanoTime() + timeout);
        } catch (Elsewhere gone) {      // only a server of a Cluster is retired
            failures.increment();
            throw new RedisException(closed ? "the application is closing: Redis takes no more commands" : "this server of the Redis Cluster is no primary any more: try again");
        } catch (RuntimeException e) {
            failures.increment();
            throw e;
        }
    }

    @Override public Object ask(Object[] command) { return counted(Command.encode(longest, command), 1)[0]; }

    @Override public Object[] together(List<Object[]> commands) { return counted(Command.encode(longest, commands), commands.size()); }

    @Override public Object[] atomic(List<Object[]> commands) { return together(commands); }

    @Override public List<Link> parts() { return List.of(this); }

    private Line current(long deadline) throws Elsewhere {
        Line now = line;
        if (now != null && now.open()) return now;
        lock.lock();
        try {
            while (true) {
                if (retired && (line == null || !line.open())) throw new Elsewhere();
                if (closed) throw new RedisException("the application is closing: Redis takes no more commands");
                now = line;
                if (now != null && now.open()) return now;
                // one that just broke: ended() has not said so yet, and the time without one begins now
                long since = now != null ? System.nanoTime() : downSince;
                if (now == null) connect();
                long left = Math.min(deadline, since + timeout) - System.nanoTime();
                if (left <= 0) throw new RedisException("Redis " + server() + " cannot be reached" + reason(lastError), lastError);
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
    @Override public void first() {
        lock.lock();
        try {
            if (closed || line != null && line.open()) return;
        } finally {
            lock.unlock();
        }
        try {
            opened(open());
        } catch (IOException | RuntimeException e) {
            throw new RedisException("cannot connect to Redis " + server() + reason(e), e);
        }
    }

    /** With the lock: has somebody connect, if nobody does. */
    private void connect() {
        if (connecting || closed || retired) return;
        connecting = true;
        if (sentinels != null) sentinels.watch();
        start("summer-redis-connect", () -> {
            int failed = 0;
            while (true) {
                lock.lock();
                try {
                    if (closed || retired) {
                        connecting = false;     // or one that is revived could never connect again
                        return;
                    }
                } finally {
                    lock.unlock();
                }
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
                    if (first && !closed) LOG.log(System.Logger.Level.WARNING, "Redis " + server() + " cannot be reached, trying again" + reason(e));
                    if (trouble != null && !closed) trouble.run();
                    long pause = Math.min(LONGEST_PAUSE, 50L << Math.min(failed++, 6));
                    // servers that lost it together come back one by one
                    pause(TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextLong(pause / 2, pause + 1)));
                }
            }
        });
    }

    /** Waits before the next attempt, unless Sentinel has news. */
    private void pause(long nanos) {
        lock.lock();
        try {
            while (nanos > 0 && !hurried && !closed) nanos = hurry.awaitNanos(nanos);
        } catch (InterruptedException closing) {
            // closed says so
        } finally {
            hurried = false;
            lock.unlock();
        }
    }

    private void start(String name, Runnable work) {
        Thread thread = Thread.ofVirtual().name(name).unstarted(work);
        threads.removeIf(t -> !t.isAlive());
        threads.add(thread);
        thread.start();
    }

    private void opened(Line fresh) {
        Address before = at;
        boolean elsewhere = before != null && !before.equals(fresh.to);
        // before anybody can read from it: what was written last to the old one may be missing on this one
        if (elsewhere) failedOver.forEach(Runnable::run);
        boolean back;
        lock.lock();
        try {
            connecting = false;
            if (closed || line != null && line.open()) {        // two at the start
                fresh.fail(new IOException("not needed"));
                return;
            }
            line = fresh;
            at = fresh.to;
            if (elsewhere) heldUntil = 0;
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
        if (sentinels != null) sentinels.watch();
        if (elsewhere) {
            moves.increment();
            leave(fresh.to);
            LOG.log(System.Logger.Level.INFO, "the primary of Redis is " + fresh.to + " now, it was " + before);
        }
        Follower follows = follower;
        if (follows != null && !fresh.followed) tell(fresh, follows);      // it came while this one was being opened
        if (!fresh.open()) ended(fresh);        // before it was the current one
        if (back) LOG.log(System.Logger.Level.INFO, "Redis " + server() + " is back");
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
        // one that leads to no primary stays silent: it would tell again what the primaries tell, its own writes too
        if (follows != null && !retired) follows.lost.run();
        if (!closed) LOG.log(System.Logger.Level.INFO, "the connection to Redis " + server() + " ended" + reason(which.why()));
        if (trouble != null && !closed) trouble.run();
    }

    /**
     * Sentinel is about to make a replica the primary. What this one takes from then on is thrown away, so nothing more goes to it:
     * commands wait until the new one is there. Not for ever, a failover can fail.
     */
    private void leaving(Sentinels.Primary primary) {
        Line now = line;
        if (now == null || primary.port() != now.to.port() || !primary.host().equals(now.to.host())) return;
        long until = System.nanoTime() + Math.min(timeout * 3 / 4, LONGEST_HOLD);
        heldUntil = until == 0 ? 1 : until;
    }

    private void held(long deadline) {
        lock.lock();
        try {
            while (!closed && heldUntil != 0) {
                long now = System.nanoTime();
                if (heldUntil - now <= 0) heldUntil = 0;        // it did not happen: on with the one there is
                else if (deadline - now <= 0) throw new RedisException("Redis is failing over: the command was not sent");
                else changed.awaitNanos(Math.min(heldUntil, deadline) - now);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RedisException("interrupted while waiting for a failover of Redis: the command was not sent");
        } finally {
            lock.unlock();
        }
    }

    /** What the Sentinels say: leaves a server that is not the primary any more. */
    private void said(Sentinels.Primary primary) {
        Line now;
        lock.lock();
        try {
            now = line;
            if (now == null || !now.open()) {
                Attempt under = attempt;
                // it can hang for long on a server that does not answer
                if (under != null && primary.epoch() >= under.epoch() && (primary.port() != under.to().port() || !primary.host().equals(under.to().host()))) {
                    close(under.socket());
                }
                hurried = true;
                hurry.signalAll();
                return;
            }
            if (primary.epoch() < now.epoch) return;        // from one that is behind
            if (primary.port() == now.to.port() && primary.host().equals(now.to.host())) {
                now.epoch = primary.epoch();
                return;
            }
        } finally {
            lock.unlock();
        }
        leave(target.server().at(primary.host(), primary.port()));
        now.fail(new IOException("Sentinel names another primary"));
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            // it is gone either way
        }
    }

    /** Ends the connections that wait on another server than this: nothing more will come there. */
    private void leave(Address primary) {
        for (Line each : own) if (!each.to.equals(primary)) each.fail(new IOException("the primary is another server now"));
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

    /** The shared connection: to the server, or to the primary as Sentinel names it now. */
    private Line open() throws IOException {
        Address to = target.server();
        long epoch = 0;
        if (sentinels != null) {
            Sentinels.Primary primary = sentinels.primary();
            to = named(primary);
            epoch = primary.epoch();
        }
        Line fresh = ready(to, epoch);
        fresh.epoch = epoch;
        return fresh;
    }

    /** Where Sentinel says to go. Whoever connects there comes through here: the same rule holds as for the addresses of redis.url. */
    private Address named(Sentinels.Primary primary) throws IOException {
        Address to = target.server().at(primary.host(), primary.port());
        if (!to.tls() && !to.password().isEmpty() && !to.here() && !allowPlaintext) {
            throw new IOException("Sentinel names " + to + " as primary, and the password would go there unencrypted. Use rediss-sentinel://, or set "
                    + "redis.allow-plaintext=true if nobody else can listen on that network");
        }
        return to;
    }

    /** A connection that is ready: logged in, the right server, the right database. */
    private Line ready(Address to, long epoch) throws IOException {
        Line[] self = new Line[1];
        Line fresh;
        try {
            fresh = raw(to, "summer-redis-read", this::pushed, () -> ended(self[0]), socket -> {
                if (sentinels != null) attempt = new Attempt(socket, to, epoch);
            });
        } catch (IOException e) {
            attempt = null;
            throw e;
        }
        self[0] = fresh;
        boolean ready = false;
        try {
            greet(fresh);
            Follower follows = follower;
            if (follows != null) follow(fresh, follows);
            ready = true;
            return fresh;
        } finally {
            attempt = null;
            if (!ready) fresh.fail(new IOException("not ready"));
        }
    }

    private Line raw(Address address, String name, Consumer<List<Object>> pushed, Runnable ended) throws IOException {
        return raw(address, name, pushed, ended, socket -> { });
    }

    /** @param made gets the socket before it connects: closing it ends the attempt */
    private Line raw(Address address, String name, Consumer<List<Object>> pushed, Runnable ended, Consumer<Socket> made) throws IOException {
        Socket tcp = new Socket();
        made.accept(tcp);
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
            line.to = address;
            ready = true;
            return line;
        } catch (java.net.UnknownHostException e) {
            throw new IOException("there is no host " + address.host(), e);
        } finally {
            if (!ready) tcp.close();
        }
    }

    /** One command on a connection that is being set up, or on one to Sentinel. */
    static Object ask(Line line, long timeout, Object... command) throws IOException {
        try {
            Object answer = line.ask(Command.encode(Answers.LARGEST, command), 1, System.nanoTime() + timeout)[0];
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
        Address address = line.to;
        Object hello;
        try {
            hello = address.password().isEmpty() ? ask(line, timeout, "HELLO", 3)
                    : ask(line, timeout, "HELLO", 3, "AUTH", address.user().isEmpty() ? "default" : address.user(), address.password());
        } catch (RedisException e) {
            String said = String.valueOf(e.getMessage());
            if (said.contains("NOAUTH")) throw new RedisException("it asks for a password: set redis.password");
            if (said.contains("WRONGPASS")) throw new RedisException("it does not accept redis.user and redis.password");
            throw e;
        }
        if (!(hello instanceof Map<?, ?> about)) throw new IOException("the server does not greet as Redis does");
        supported(String.valueOf(about.get("server")), String.valueOf(about.get("version")));
        boolean member = "cluster".equals(about.get("mode"));
        if (member && trouble == null) throw new RedisException("it is part of a Redis Cluster: redis.url is then redis-cluster://host:6379,host:6379");
        if (!member && trouble != null) throw new RedisException("it is not part of a Redis Cluster: redis.url is then redis://host:6379");
        if ("sentinel".equals(about.get("mode"))) {
            throw new RedisException("this is Sentinel, not Redis itself: redis.url is then redis-sentinel://host:26379/name");
        }
        // in a Cluster one that became a replica says where its primary is
        if (!member && !"master".equals(about.get("role"))) {
            throw new RedisException(sentinels == null ? "it is a replica, which takes no changes: redis.url is the address of the primary"
                    : "Sentinel names " + address + " as primary, and it is a replica: the failover is not over");
        }
        if (address.database() != 0) ask(line, timeout, "SELECT", address.database());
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

    @Override public void follow(String prefix, Consumer<List<String>> changed, Runnable lost) {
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

    @Override public void failedOver(Runnable then) { failedOver.add(then); }

    Address address() { return target.server(); }

    /** Ends the connections that wait: the server is no primary any more, nothing will come there. */
    void dropWaiting() {
        for (Line each : own) each.fail(new IOException("the server is no primary any more"));
    }

    /** Connects in the background, if not connected. */
    void warm() {
        lock.lock();
        try {
            if (line == null || !line.open()) connect();
        } finally {
            lock.unlock();
        }
    }

    /** Its server is no primary any more. */
    void retire() {
        lock.lock();
        try {
            retired = true;
            changed.signalAll();
            hurry.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** It is a primary again. */
    void revive() {
        if (!retired) return;
        lock.lock();        // or the thread that connects could be about to stop
        try {
            retired = false;
        } finally {
            lock.unlock();
        }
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
        ask(line, timeout, "CLIENT", "TRACKING", "ON", "BCAST", "PREFIX", follows.prefix, "NOLOOP");
        line.followed = true;
    }

    private void pushed(List<Object> message) {
        Follower follows = follower;
        if (follows == null || retired || message.size() < 2 || !"invalidate".equals(Answers.text(message.getFirst()))) return;
        if (!(message.get(1) instanceof List<?> keys)) {        // null: the whole database was emptied
            follows.lost.run();
            return;
        }
        List<String> names = new ArrayList<>(keys.size());
        for (Object key : keys) names.add(String.valueOf(Answers.text(key)));
        follows.changed.accept(names);
    }

    // ---------------------------------------------------------------- waiting

    @Override public Waits waiting(Set<RedisLink.Waiting> all) { return new Waits(all); }

    /** A connection of its own, for commands that wait. For one thread at a time. */
    final class Waits implements RedisLink.Waiting {
        private final Set<RedisLink.Waiting> all;
        private volatile Line mine;
        private volatile boolean over;

        private Waits(Set<RedisLink.Waiting> all) { this.all = all; }

        @Override public Object call(Duration longestWait, Object... command) {
            Object answer = answer(longestWait, Command.encode(longest, command));
            if (answer instanceof Answers.Refused refused) throw Answers.error(refused);
            return Answers.text(answer);
        }

        /** As it came, an error included. */
        Object answer(Duration longestWait, byte[] command) {
            Line now = mine;
            try {
                Address primary = at;
                if (now == null || !now.open() || sentinels != null && primary != null && !primary.equals(now.to)) {
                    drop(new IOException("another is needed"));
                    if (over || closed) throw new RedisException("this connection to Redis is closed");
                    now = open();
                    mine = now;
                }
                if (over) throw new RedisException("this connection to Redis is closed");
                Object got = now.ask(command, 1, System.nanoTime() + longestWait.toNanos() + timeout)[0];
                if (got instanceof Answers.Refused) drop(new IOException("refused"));
                return got;
            } catch (IOException | Line.NotSent e) {
                drop(e);
                if (trouble != null && !closed) trouble.run();
                throw new RedisException("cannot reach Redis " + server() + reason(e), e);
            } catch (RedisException e) {
                drop(e);
                throw e;
            } finally {
                if (over) drop(new IOException("closed"));
            }
        }

        private Line open() throws IOException {
            Address to = target.server();
            if (sentinels != null) {
                Line shared = line;
                if (shared != null && shared.open()) to = shared.to;
                else to = named(sentinels.primary());
            }
            Line[] self = new Line[1];
            Line fresh = raw(to, "summer-redis-wait", message -> { }, () -> {
                if (self[0] != null) own.remove(self[0]);
            });
            self[0] = fresh;
            own.add(fresh);
            if (!fresh.open()) own.remove(fresh);       // it ended before it was there
            boolean ready = false;
            try {
                greet(fresh);
                ready = true;
                return fresh;
            } finally {
                if (!ready) fresh.fail(new IOException("not ready"));
            }
        }

        private void drop(Throwable why) {
            Line now = mine;
            mine = null;
            if (now != null) now.fail(why);
        }

        @Override public void close() {
            over = true;
            all.remove(this);
            drop(new IOException("closed"));
        }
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
            hurry.signalAll();
        } finally {
            lock.unlock();
        }
        if (sentinels != null) sentinels.close();
        if (now != null) now.fail(new IOException("the application is closing"));
        running.forEach(Thread::interrupt);
    }
}
