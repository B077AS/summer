package io.github.b077as.summer.redis;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Asks the Sentinels which server is the primary. All of them at once, and of what they say the newest counts: each failover has a
 * number ({@code config-epoch}), so one Sentinel that is behind cannot send anybody back to the old primary. A connection to each is
 * kept, on which they say when the primary changes; because such a message can be lost, they are asked again every few seconds too.
 * <p>
 * Only the Sentinels of {@code redis.url} are asked. Those they know of are not added: whoever can make one up would get the password.
 */
final class Sentinels implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.redis");
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._:%-]{1,255}");
    private static final byte[] PING = Command.encode(16, "PING");
    private static final String LEAVING = "+failover-state-send-slaveof-noone";
    private static final long QUIET = TimeUnit.SECONDS.toNanos(5);
    private static final long EVERY = TimeUnit.SECONDS.toNanos(5);
    /** How long the others are waited for after one has answered. */
    private static final long OTHERS = TimeUnit.MILLISECONDS.toNanos(100);

    record Primary(String host, int port, long epoch) { }

    /** Opens a connection. */
    interface Dialer {
        Line dial(Address to, String thread, Consumer<List<Object>> pushed) throws IOException;
    }

    /** It does not know the name. */
    private static final class Unknown extends IOException {
        private static final long serialVersionUID = 1L;

        Unknown(String message) { super(message); }
    }

    private static final class One {
        final Address address;
        final ReentrantLock lock = new ReentrantLock();
        volatile Line line;
        /** That it lets nobody be told has been said. */
        volatile boolean warned;

        One(Address address) { this.address = address; }
    }

    private final List<One> all;
    private final String name;
    private final long timeout;
    private final Dialer dialer;
    private final Consumer<Primary> said;
    private final Consumer<Primary> leaving;
    private final AtomicBoolean asking = new AtomicBoolean();
    private volatile boolean again;
    private volatile boolean closed;
    private Thread watch;

    /**
     * @param said    gets what the Sentinels say when nobody has asked: after a message of theirs, and every few seconds
     * @param leaving gets the primary that is about to be replaced
     */
    Sentinels(List<Address> sentinels, String name, long timeout, Dialer dialer, Consumer<Primary> said, Consumer<Primary> leaving) {
        this.all = sentinels.stream().map(One::new).toList();
        this.name = name;
        this.timeout = timeout;
        this.dialer = dialer;
        this.said = said;
        this.leaving = leaving;
    }

    String name() { return name; }

    // ---------------------------------------------------------------- asking

    /** The primary, as the Sentinel that knows the most says. */
    Primary primary() throws IOException {
        var answers = new LinkedBlockingQueue<Object>();
        for (One one : all) {
            Thread.ofVirtual().name("summer-redis-sentinel").start(() -> {
                try {
                    answers.add(ask(one));
                } catch (Throwable e) {
                    answers.add(e);
                }
            });
        }
        long until = System.nanoTime() + 2 * timeout;       // connecting and asking
        Primary best = null;
        Throwable first = null;
        boolean unknown = false;
        try {
            for (int left = all.size(); left > 0; left--) {
                Object answer = answers.poll(until - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (answer == null) break;
                if (answer instanceof Primary primary) {
                    if (best == null) until = Math.min(until, System.nanoTime() + OTHERS);
                    if (best == null || primary.epoch() > best.epoch()) best = primary;
                } else {
                    unknown |= answer instanceof Unknown;
                    if (first == null) first = (Throwable) answer;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while asking Sentinel");
        }
        if (best != null) return best;
        if (unknown) throw new IOException("the Sentinels do not know a primary named " + name);
        String why = first == null ? "they do not answer" : first.getMessage();
        throw new IOException("no Sentinel of redis.url says where the primary is: " + why, first);
    }

    private Primary ask(One one) throws IOException {
        Line line = connected(one);
        Object[] answers;
        try {
            // the number first: an address that is newer than its number does no harm, the other way round it would
            answers = line.ask(Command.encode(1024, List.of(new Object[] {"SENTINEL", "MASTER", name}, new Object[] {"SENTINEL", "get-master-addr-by-name", name})),
                    2, System.nanoTime() + timeout);
        } catch (Line.NotSent e) {
            throw new IOException("Sentinel " + one.address + " closed the connection", line.why());
        } catch (RedisException e) {
            throw new IOException("Sentinel " + one.address + ": " + e.getMessage(), e);
        }
        for (Object answer : answers) {
            if (!(answer instanceof Answers.Refused refused)) continue;
            if (refused.text().contains("No such master")) throw new Unknown("Sentinel " + one.address + " does not know " + name);
            throw new IOException("Sentinel " + one.address + ": " + Answers.error(refused).getMessage());
        }
        return read(Answers.text(answers[0]), Answers.text(answers[1]), one.address);
    }

    /**
     * Whatever a Sentinel says is checked: a password is sent to what it names.
     *
     * @param master  what it knows about the primary, for the number of the last failover
     * @param address where it is. During a failover this is the new one as soon as there is one
     */
    static Primary read(Object master, Object address, Address from) throws IOException {
        if (master instanceof Map<?, ?> about && address instanceof List<?> where && where.size() == 2) {
            String host = String.valueOf(where.getFirst());
            String port = String.valueOf(where.getLast());
            String epoch = String.valueOf(about.get("config-epoch"));
            if (HOST.matcher(host).matches() && port.matches("[0-9]{1,5}") && epoch.matches("[0-9]{1,18}")) {
                int number = Integer.parseInt(port);
                if (number >= 1 && number <= 65535) return new Primary(host, number, Long.parseLong(epoch));
            }
        }
        throw new IOException("Sentinel " + from + " does not answer as Sentinel does");
    }

    private Line connected(One one) throws IOException {
        Line line = one.line;
        if (line != null && line.open()) return line;
        one.lock.lock();
        try {
            line = one.line;
            if (line != null && line.open()) return line;
            if (closed) throw new IOException("the application is closing");
            line = open(one);
            one.line = line;
            if (closed) line.fail(new IOException("the application is closing"));
            return line;
        } finally {
            one.lock.unlock();
        }
    }

    private Line open(One one) throws IOException {
        Address to = one.address;
        Line line;
        try {
            line = dialer.dial(to, "summer-redis-sentinel-read", this::pushed);
        } catch (IOException e) {
            throw new IOException("Sentinel " + to + " cannot be reached: " + e.getMessage(), e);
        }
        boolean ready = false;
        try {
            Object hello;
            try {
                hello = to.password().isEmpty() ? Link.ask(line, timeout, "HELLO", 3)
                        : Link.ask(line, timeout, "HELLO", 3, "AUTH", to.user().isEmpty() ? "default" : to.user(), to.password());
            } catch (RedisException e) {
                String what = String.valueOf(e.getMessage());
                if (what.contains("NOAUTH")) throw new IOException("Sentinel " + to + " asks for a password: set redis.sentinel.password");
                if (what.contains("WRONGPASS")) throw new IOException("Sentinel " + to + " does not accept redis.sentinel.user and redis.sentinel.password");
                throw new IOException("Sentinel " + to + ": " + what, e);
            }
            if (!(hello instanceof Map<?, ?> about) || !"sentinel".equals(about.get("mode"))) {
                throw new IOException(to + " is not a Sentinel: with redis-sentinel://, redis.url names the Sentinels, not Redis itself");
            }
            // the first says that a replica is about to take over, the second that it has, the third that the failover is done
            for (String event : new String[] {LEAVING, "+promoted-slave", "+switch-master"}) {
                try {
                    Link.ask(line, timeout, "SUBSCRIBE", event);
                } catch (RedisException refused) {
                    if (!one.warned) {
                        one.warned = true;
                        LOG.log(System.Logger.Level.WARNING, "Sentinel " + to + " does not say when the primary changes, so it is noticed later. Its user needs "
                                + "+subscribe &+failover-state-send-slaveof-noone &+promoted-slave &+switch-master: " + refused.getMessage());
                    }
                }
            }
            ready = true;
            return line;
        } finally {
            if (!ready) line.fail(new IOException("not ready"));
        }
    }

    // ---------------------------------------------------------------- being told

    private void pushed(List<Object> message) {
        if (message.size() < 3 || !"message".equals(Answers.text(message.getFirst()))) return;
        String event = String.valueOf(Answers.text(message.get(1)));
        // "<name> <old ip> <old port> <new ip> <new port>", or "slave <ip:port> <ip> <port> @ <name> <old ip> <old port>"
        String[] words = String.valueOf(Answers.text(message.get(2))).split(" ");
        if (event.equals("+switch-master")) {
            if (words.length == 5 && words[0].equals(name)) look();
        } else if (words.length == 8 && words[4].equals("@") && words[5].equals(name)) {
            if (event.equals("+promoted-slave")) look();
            else if (event.equals(LEAVING) && words[7].matches("[0-9]{1,5}")) leaving.accept(new Primary(words[6], Integer.parseInt(words[7]), 0));
        }
    }

    /** Asks, without anybody waiting for it, and tells {@code said}. */
    private void look() {
        again = true;
        if (!asking.compareAndSet(false, true)) return;
        Thread.ofVirtual().name("summer-redis-sentinel-look").start(() -> {
            try {
                while (again && !closed) {
                    again = false;
                    said.accept(primary());
                }
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, e.getMessage());        // whoever needs a connection says it
            } finally {
                asking.set(false);
            }
            if (again && !closed) look();
        });
    }

    /** Looks after the connections to the Sentinels from now on. */
    synchronized void watch() {
        if (watch != null || closed) return;
        watch = Thread.ofVirtual().name("summer-redis-sentinel-watch").start(() -> {
            long pause = Math.clamp(timeout / 20 / 1_000_000, 5, 100);
            long asked = System.nanoTime();
            while (!closed) {
                try {
                    Thread.sleep(pause);
                    boolean open = false;
                    for (One one : all) {
                        Line line = one.line;
                        if (line == null || !line.open()) continue;
                        open = true;
                        line.check(QUIET, PING);
                    }
                    if (System.nanoTime() - asked > (open ? EVERY : EVERY / 5)) {
                        asked = System.nanoTime();
                        look();
                    }
                } catch (InterruptedException e) {
                    // closed says so
                } catch (Throwable e) {     // an Error too: everybody relies on this thread
                    LOG.log(System.Logger.Level.ERROR, "looking after the connections to Sentinel failed", e);
                }
            }
        });
    }

    @Override public void close() {
        List<Line> open = new ArrayList<>();
        synchronized (this) {
            closed = true;
            if (watch != null) watch.interrupt();
        }
        // without their locks: whoever connects has one, and ends what it opened
        for (One one : all) if (one.line != null) open.add(one.line);
        open.forEach(line -> line.fail(new IOException("the application is closing")));
    }
}
