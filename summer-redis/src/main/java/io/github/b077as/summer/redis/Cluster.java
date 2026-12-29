package io.github.b077as.summer.redis;

import io.github.b077as.summer.core.RedisLink;

import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Redis Cluster: a {@link Link} to each primary, and a map of which slot is on which. A command goes where its key is. A server
 * that answers that it is elsewhere ({@code MOVED}, {@code ASK}) has not carried it out, so it is sent there; what may have been
 * carried out is never sent again. The map is asked for again every few seconds, at once when a server is wrong about it or cannot
 * be reached.
 * <p>
 * The client has to go where the Cluster says, so every address it names is held to the same rules as those of {@code redis.url}.
 */
final class Cluster implements Backend {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.redis");
    private static final int REDIRECTS = 5;
    private static final long TO_ANSWER = TimeUnit.MILLISECONDS.toNanos(50);
    private static final int MOST_SERVERS = 1000;
    /** How many are asked for the map at once. */
    private static final int ASKED = 3;
    private static final long REFRESH = TimeUnit.SECONDS.toNanos(5);
    /** While a primary cannot be reached. */
    private static final long REFRESH_IN_TROUBLE = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long LEAST_BETWEEN = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long FOR_THE_OTHERS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final byte[] ASKING = Command.encode(16, "ASKING");
    private static final byte[] MAP = Command.encode(16, List.of(new Object[] {"CLUSTER", "INFO"}, new Object[] {"CLUSTER", "SHARDS"}));
    private static final byte[] COMMANDS = Command.encode(16, "COMMAND");
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._:%-]{1,253}");
    private static final Pattern EPOCH = Pattern.compile("(?m)^cluster_current_epoch:([0-9]{1,18})");
    private static final Pattern REDIRECT = Pattern.compile("(MOVED|ASK) ([0-9]{1,5}) (.*):([0-9]{1,5})");

    /** The map as it was last read. Single slots are corrected in it when a server says so. */
    private record View(AtomicReferenceArray<Address> slots, Set<Address> primaries, Set<Address> replicas, long epoch) { }

    private record Follower(String prefix, Consumer<List<String>> changed, Runnable lost) { }

    private final Target target;
    private final SSLSocketFactory tls;
    private final Duration wait;
    private final long timeout;
    private final int longest;
    private final boolean allowPlaintext;

    private volatile View view;
    private volatile Keys keys;
    /** Primaries, and those that were until a moment ago. */
    private final Map<Address, Link> links = new ConcurrentHashMap<>();
    private final Map<Address, Long> leftAt = new ConcurrentHashMap<>();
    private volatile Follower follower;
    /** A slot moved, and the copies are still to be forgotten: whoever had it may not have reported its last changes. */
    private volatile boolean movedSlot;
    private final List<Runnable> failedOver = new CopyOnWriteArrayList<>();

    /** One map is put in place at a time. */
    private final ReentrantLock installing = new ReentrantLock();
    private int behind;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition wanted = lock.newCondition();
    private final Condition refreshed = lock.newCondition();
    private boolean asked;
    /** How many times the map has been asked for, and how many of those are done. */
    private long begun;
    private long done;
    private Thread refresher;
    private volatile boolean closed;

    private final LongAdder failures = new LongAdder();
    /** Of links that are closed. */
    private final LongAdder connections = new LongAdder();
    private final LongAdder moves = new LongAdder();

    Cluster(Target target, SSLSocketFactory tls, Duration timeout, int longest, boolean allowPlaintext) {
        this.target = target;
        this.tls = tls;
        this.wait = timeout;
        this.timeout = timeout.toNanos();
        this.longest = longest;
        this.allowPlaintext = allowPlaintext;
    }

    // ---------------------------------------------------------------- the servers

    private Link link(Address address) {
        Link found = links.computeIfAbsent(address, a -> {
            Link link = new Link(new Target(a, List.of(), "", List.of()), tls, wait, longest, allowPlaintext, this::refreshSoon);
            Follower follows = follower;
            if (follows != null) link.follow(follows.prefix, follows.changed, follows.lost);
            return link;
        });
        if (closed) found.close();      // made while close() was closing the others
        return found;
    }

    private Link primary(Address address) {
        leftAt.remove(address);
        Link link = link(address);
        link.revive();
        return link;
    }

    private View view() {
        View now = view;
        if (now != null) return now;
        if (closed) throw new RedisException("the application is closing: Redis takes no more commands");
        first();
        return view;
    }

    /** Where the key of this command is, or any primary. */
    private Link route(Object[] command) {
        View now = view();
        int at = keys.key(command);
        if (at > 0) {
            Address owner = now.slots.get(Keys.slot(Command.bytes(command[at])));
            if (owner != null) return primary(owner);
        }
        return any(now);
    }

    private Link any(View now) {
        List<Address> primaries = List.copyOf(now.primaries);
        int from = ThreadLocalRandom.current().nextInt(primaries.size());
        for (int i = 0; i < primaries.size(); i++) {
            Link link = primary(primaries.get((from + i) % primaries.size()));
            if (link.connected()) return link;
        }
        return primary(primaries.get(from));
    }

    @Override public List<Link> parts() {
        List<Link> out = new ArrayList<>();
        for (Address address : view().primaries) out.add(primary(address));
        return out;
    }

    // ---------------------------------------------------------------- asking

    @Override public Object ask(Object[] command) {
        byte[] bytes = Command.encode(longest, command);
        long deadline = System.nanoTime() + timeout;
        try {
            return carry(command, bytes, 1, false, deadline)[0];
        } catch (RuntimeException e) {
            failures.increment();
            throw e;
        }
    }

    @Override public Object[] atomic(List<Object[]> commands) {
        byte[] bytes = Command.encode(longest, commands);
        Object[] keyed = commands.getFirst();
        int slot = -1;
        view();
        for (Object[] each : commands.subList(1, commands.size() - 1)) {
            int at = keys.key(each);
            if (at <= 0) continue;
            int its = Keys.slot(Command.bytes(each[at]));
            if (slot >= 0 && its != slot) {
                throw new IllegalArgumentException("redis.atomic in a Redis Cluster takes keys of one slot. Give them the same name in braces, as cart:{17} and orders:{17}");
            }
            slot = its;
            keyed = each;
        }
        try {
            return carry(keyed, bytes, commands.size(), true, System.nanoTime() + timeout);
        } catch (RuntimeException e) {
            failures.increment();
            throw e;
        }
    }

    @Override public Object[] together(List<Object[]> commands) {
        long deadline = System.nanoTime() + timeout;
        try {
            Map<Link, List<Integer>> where = new LinkedHashMap<>();
            for (int i = 0; i < commands.size(); i++) where.computeIfAbsent(route(commands.get(i)), link -> new ArrayList<>()).add(i);
            Object[] out = new Object[commands.size()];
            boolean[] done = new boolean[commands.size()];
            record Part(Link link, Link.Sent sent, List<Integer> at) { }
            List<Part> parts = new ArrayList<>(where.size());
            for (var each : where.entrySet()) {
                List<Object[]> own = new ArrayList<>(each.getValue().size());
                for (int i : each.getValue()) own.add(commands.get(i));
                try {
                    parts.add(new Part(each.getKey(), each.getKey().submit(Command.encode(longest, own), own.size(), deadline), each.getValue()));
                } catch (Link.Elsewhere e) {
                    // one by one below
                }
            }
            for (Part part : parts) {
                try {
                    Object[] got = part.link.await(part.sent);
                    for (int i = 0; i < got.length; i++) {
                        int at = part.at.get(i);
                        out[at] = got[i];
                        done[at] = refusal(got[i]) == null;
                    }
                } catch (Link.Elsewhere e) {
                    // one by one below
                }
            }
            for (int i = 0; i < out.length; i++) {
                if (!done[i]) out[i] = carry(commands.get(i), Command.encode(longest, commands.get(i)), 1, false, deadline)[0];
            }
            return out;
        } catch (RuntimeException e) {
            failures.increment();
            throw e;
        }
    }

    /** Sends to where the key is, and goes where the servers say, until one has carried it out. */
    private Object[] carry(Object[] command, byte[] bytes, int answers, boolean block, long deadline) {
        Link to = route(command);
        boolean asking = false;
        int redirects = 0;
        long pause = TimeUnit.MILLISECONDS.toNanos(5);
        while (true) {
            Object[] got;
            try {
                if (asking) {
                    byte[] both = Arrays.copyOf(ASKING, ASKING.length + bytes.length);
                    System.arraycopy(bytes, 0, both, ASKING.length, bytes.length);
                    Object[] with = to.send(both, answers + 1, deadline);
                    got = Arrays.copyOfRange(with, 1, with.length);
                } else {
                    got = to.send(bytes, answers, deadline);
                }
            } catch (Link.Elsewhere e) {
                if (System.nanoTime() - deadline > 0) throw new RedisException("the Redis Cluster keeps changing: the command was not sent");
                to = route(command);
                asking = false;
                continue;
            }
            String said = block ? aborted(got) : refusal(got[0]);
            if (said == null) return got;
            Matcher redirect = REDIRECT.matcher(said);
            if (redirect.matches()) {
                if (++redirects > REDIRECTS) return got;
                int slot = Integer.parseInt(redirect.group(2));
                if (slot >= Keys.SLOTS) return got;
                Address where = address(redirect.group(3).isEmpty() ? to.address().host() : redirect.group(3), Integer.parseInt(redirect.group(4)));
                asking = redirect.group(1).equals("ASK");
                to = asking ? asked(where, deadline) : moved(slot, where, deadline);
                continue;
            }
            // the Cluster cannot take it right now, and says so before doing anything
            // asked again with no time left for the answer, it would look as if it might have been carried out
            if (System.nanoTime() + pause + TO_ANSWER - deadline >= 0) return got;
            // a move under way sends to and fro until it is done: that is no loop, and the time limits it
            redirects = 0;
            if (!said.startsWith("TRYAGAIN")) refreshSoon();
            try {
                TimeUnit.NANOSECONDS.sleep(pause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RedisException("interrupted while waiting for the Redis Cluster: the command was not carried out");
            }
            pause = Math.min(pause * 2, TimeUnit.MILLISECONDS.toNanos(100));
            to = route(command);
            asking = false;
        }
    }

    /** What the server said, if that means it did not carry the command out and may be asked again. */
    private static String refusal(Object answer) {
        if (!(answer instanceof Answers.Refused(String text))) return null;
        return text.startsWith("MOVED ") || text.startsWith("ASK ") || text.startsWith("TRYAGAIN") || text.startsWith("CLUSTERDOWN")
                || text.startsWith("LOADING") || text.startsWith("MASTERDOWN") || text.startsWith("READONLY") ? text : null;
    }

    /** The same for a block of commands: null unless nothing of it was done. */
    private static String aborted(Object[] got) {
        if (!(got[got.length - 1] instanceof Answers.Refused)) return null;
        for (Object each : got) {
            String said = refusal(each);
            if (said != null) return said;
        }
        return null;
    }

    private Link moved(int slot, Address to, long deadline) {
        View now = view;
        if (!now.primaries.contains(to)) {
            refreshNow(deadline);
            now = view;
            if (!now.primaries.contains(to)) {
                if (!now.replicas.contains(to)) throw new RedisException("Redis redirects to " + to + ", which is not a server of the Cluster");
                // it took over from its primary, and the map does not say so yet
                failedOver.forEach(Runnable::run);
                lost();
                moves.increment();
                now.replicas.remove(to);
                now.primaries.add(to);
            }
        } else if (!to.equals(now.slots.get(slot))) {
            movedSlot = true;
            refreshSoon();
        }
        now.slots.set(slot, to);
        return primary(to);
    }

    private Link asked(Address to, long deadline) {
        View now = view;
        if (!now.primaries.contains(to) && !now.replicas.contains(to)) {
            refreshNow(deadline);
            now = view;
            if (!now.primaries.contains(to) && !now.replicas.contains(to)) {
                throw new RedisException("Redis redirects to " + to + ", which is not a server of the Cluster");
            }
        }
        return primary(to);
    }

    /** Where the Cluster says to go. Whoever connects there comes through here. */
    private Address address(String host, int port) {
        if (!HOST.matcher(host).matches() || port < 1 || port > 65535) throw new RedisException("the Redis Cluster names something that is no address");
        Address to = target.server().at(host, port);
        if (!to.tls() && !to.password().isEmpty() && !to.here() && !allowPlaintext) {
            throw new RedisException("the Redis Cluster names " + to + ", and the password would go there unencrypted. Use rediss-cluster://, or set "
                    + "redis.allow-plaintext=true if nobody else can listen on that network");
        }
        return to;
    }

    // ---------------------------------------------------------------- the map

    /** At the start: asks the servers of redis.url in turn for the map. */
    @Override public void first() {
        if (view != null) return;
        installing.lock();
        try {
            if (view != null || closed) return;
            RedisException why = null;
            for (Address seed : target.cluster()) {
                Link link = link(seed);
                try {
                    link.first();
                    Object[] got = link.send(COMMANDS, 1, System.nanoTime() + timeout);
                    keys = new Keys(Answers.text(got[0]));
                    install(map(link));
                    break;
                } catch (Link.Elsewhere e) {
                    why = new RedisException("the Redis Cluster changed while it was asked");
                } catch (RedisException e) {
                    why = e;
                }
            }
            if (view == null) {
                links.values().forEach(Link::close);
                links.clear();
                throw why == null ? new RedisException("no server of the Redis Cluster answered") : why;
            }
        } finally {
            installing.unlock();
        }
        for (Link link : parts()) {
            try {
                link.first();
            } catch (RedisException e) {
                LOG.log(System.Logger.Level.WARNING, "one primary of the Redis Cluster is not there: " + e.getMessage());
                link.warm();
            }
        }
        lock.lock();
        try {
            if (refresher == null && !closed) refresher = Thread.ofVirtual().name("summer-redis-cluster").start(this::refresh);
        } finally {
            lock.unlock();
        }
    }

    private View map(Link link) {
        try {
            Object[] got = link.send(MAP, 2, System.nanoTime() + timeout);
            return read(Answers.text(got[0]), Answers.text(got[1]), link.address().host());
        } catch (Link.Elsewhere e) {
            throw new RedisException("the server is not one of the Cluster any more");
        }
    }

    /**
     * The answers of {@code CLUSTER INFO} and {@code CLUSTER SHARDS}. A map that is wrong in one place is refused as a whole.
     *
     * @param asked the host of who was asked: what a server means by an address it leaves empty
     */
    private View read(Object info, Object shards, String asked) {
        Matcher epoch = EPOCH.matcher(String.valueOf(info));
        if (!epoch.find() || !(shards instanceof List<?> list)) throw wrong("does not say what its map is");
        AtomicReferenceArray<Address> slots = new AtomicReferenceArray<>(Keys.SLOTS);
        Set<Address> primaries = ConcurrentHashMap.newKeySet();
        Set<Address> replicas = ConcurrentHashMap.newKeySet();
        int servers = 0;
        boolean assigned = false;
        for (Object each : list) {
            if (!(each instanceof Map<?, ?> shard) || !(shard.get("slots") instanceof List<?> ranges) || !(shard.get("nodes") instanceof List<?> nodes)
                    || ranges.size() % 2 != 0) {
                throw wrong("gives a map that cannot be read");
            }
            servers += nodes.size();
            if (servers > MOST_SERVERS) throw wrong("names more than " + MOST_SERVERS + " servers");
            Address primary = null;
            boolean failed = true;
            List<Address> others = new ArrayList<>();
            for (Object one : nodes) {
                if (!(one instanceof Map<?, ?> node)) throw wrong("gives a map that cannot be read");
                Object endpoint = node.get("endpoint");
                if ("?".equals(endpoint)) continue;         // it does not know its own name
                Object port = node.get(target.server().tls() ? "tls-port" : "port");
                if (!(port instanceof Long number)) {
                    if (target.server().tls()) throw wrong("names a server without a TLS port: it needs tls-replication and tls-cluster");
                    throw wrong("names a server without a port that is not TLS: use rediss-cluster://");
                }
                String host = endpoint == null || endpoint.toString().isEmpty() ? asked : endpoint.toString();
                Address address = address(host, (int) Math.min(number, 70_000));
                boolean down = "fail".equals(node.get("health"));
                // after a failover the old primary can still be listed as one
                if ("master".equals(node.get("role")) && (primary == null || failed && !down)) {
                    if (primary != null) others.add(primary);
                    primary = address;
                    failed = down;
                } else {
                    others.add(address);
                }
            }
            replicas.addAll(others);
            if (primary == null) continue;
            if (ranges.isEmpty() && failed) replicas.add(primary);      // not one any more
            else primaries.add(primary);         // one with no slots yet counts too
            for (int i = 0; i < ranges.size(); i += 2) {
                if (!(ranges.get(i) instanceof Long from) || !(ranges.get(i + 1) instanceof Long to) || from < 0 || to < from || to >= Keys.SLOTS) {
                    throw wrong("gives slots that there are not");
                }
                for (int slot = from.intValue(); slot <= to; slot++) {
                    if (!slots.compareAndSet(slot, null, primary)) throw wrong("gives one slot to two servers");
                    assigned = true;
                }
            }
        }
        if (!assigned) throw wrong("has no slots assigned to any server");
        replicas.removeAll(primaries);
        return new View(slots, primaries, replicas, Long.parseLong(epoch.group(1)));
    }

    private static RedisException wrong(String what) { return new RedisException("the Redis Cluster " + what); }

    private void install(View fresh) {
        installing.lock();
        try {
            if (closed) return;
            View old = view;
            if (old != null && fresh.epoch < old.epoch) {
                // from one that is behind. If all say so for long, the Cluster was made anew
                if (++behind < 6) return;
                LOG.log(System.Logger.Level.WARNING, "the Redis Cluster counts from a lower number than before: it was made anew");
            }
            behind = 0;
            List<Address> gone = new ArrayList<>();
            boolean moved = false;
            if (old != null) {
                for (Address before : old.primaries) if (!fresh.primaries.contains(before)) gone.add(before);
                for (int slot = 0; slot < Keys.SLOTS && !moved; slot++) {
                    Address was = old.slots.get(slot);
                    moved = was != null && !was.equals(fresh.slots.get(slot));
                }
            }
            if (!gone.isEmpty()) {
                // before anything goes to the new ones: what was written last to the old may be missing there
                failedOver.forEach(Runnable::run);
                moves.add(gone.size());
                LOG.log(System.Logger.Level.INFO, "the Redis Cluster has other primaries: " + gone + " no longer, now " + fresh.primaries);
            }
            view = fresh;
            if (moved || movedSlot) {
                movedSlot = false;
                lost();
            }
            for (Address address : fresh.primaries) {
                Link link = primary(address);
                if (old != null) link.warm();       // at the start first() connects them, and says what is wrong
            }
            long now = System.nanoTime();
            for (var each : links.entrySet()) {
                if (fresh.primaries.contains(each.getKey()) || leftAt.putIfAbsent(each.getKey(), now) != null) continue;
                each.getValue().retire();
                if (gone.contains(each.getKey())) each.getValue().dropWaiting();
            }
        } finally {
            installing.unlock();
        }
    }

    /** Changes may have gone unreported: the copies here are forgotten. */
    private void lost() {
        Follower follows = follower;
        if (follows != null) follows.lost.run();
    }

    private void refreshSoon() {
        lock.lock();
        try {
            asked = true;
            wanted.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Has the map asked for, and waits for it: for one that was asked after now. */
    private void refreshNow(long deadline) {
        lock.lock();
        try {
            long needed = begun + 1;
            while (!closed && done < needed && deadline - System.nanoTime() > 0) {
                asked = true;
                wanted.signalAll();
                refreshed.awaitNanos(deadline - System.nanoTime());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            lock.unlock();
        }
    }

    private void refresh() {
        long last = System.nanoTime();
        String said = null;
        while (!closed) {
            boolean trouble = view.primaries.stream().anyMatch(address -> !primary(address).connected());
            lock.lock();
            try {
                long left = (trouble ? REFRESH_IN_TROUBLE : REFRESH) - (System.nanoTime() - last);
                while (!closed && !asked && left > 0) left = wanted.awaitNanos(left);
                long soon = LEAST_BETWEEN - (System.nanoTime() - last);
                while (!closed && soon > 0) soon = wanted.awaitNanos(soon);
                asked = false;
                begun++;
            } catch (InterruptedException e) {
                continue;       // closed says so
            } finally {
                lock.unlock();
            }
            if (closed) return;
            last = System.nanoTime();
            try {
                View best = gather();
                if (best != null) install(best);
                said = null;
            } catch (Throwable e) {     // an Error too: nobody else would ask
                if (!closed && !String.valueOf(e.getMessage()).equals(said)) {
                    said = String.valueOf(e.getMessage());
                    LOG.log(System.Logger.Level.WARNING, "the map of the Redis Cluster cannot be read: " + said);
                }
            }
            closeLeft(System.nanoTime() - timeout);
            lock.lock();
            try {
                done = begun;
                refreshed.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    /** Asks a few at once, and takes what the one that knows the most says. Null if nobody answers. */
    private View gather() throws InterruptedException {
        List<Link> connected = new ArrayList<>();
        for (Address address : view.primaries) if (primary(address).connected()) connected.add(primary(address));
        Collections.shuffle(connected);
        List<Link> some = new ArrayList<>(connected.subList(0, Math.min(ASKED, connected.size())));
        if (some.isEmpty()) for (Address seed : target.cluster()) some.add(primary(seed));
        record Said(View view, RuntimeException error) { }
        LinkedBlockingQueue<Said> answers = new LinkedBlockingQueue<>();
        for (Link link : some) {
            Thread.ofVirtual().name("summer-redis-map").start(() -> {
                try {
                    answers.add(new Said(map(link), null));
                } catch (RuntimeException e) {
                    answers.add(new Said(null, e));
                }
            });
        }
        View best = null;
        RuntimeException error = null;
        long until = System.nanoTime() + timeout;
        for (int i = 0; i < some.size(); i++) {
            Said one = answers.poll(until - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (one == null) break;
            if (one.view == null) {
                error = one.error;
                continue;
            }
            if (best == null) until = Math.min(until, System.nanoTime() + FOR_THE_OTHERS);
            if (best == null || one.view.epoch > best.epoch) best = one.view;
        }
        if (best == null && error != null) throw error;
        return best;
    }

    /** Closes the links that have led to no primary for a while, so that what was sent over them got its answer. */
    private void closeLeft(long before) {
        for (var each : leftAt.entrySet()) {
            if (each.getValue() - before > 0) continue;
            Link[] gone = {null};
            // one that is a primary again meanwhile stays
            links.computeIfPresent(each.getKey(), (address, link) -> {
                if (!leftAt.remove(address, each.getValue())) return link;
                gone[0] = link;
                return null;
            });
            if (gone[0] == null) continue;
            gone[0].close();
            // or what it counted would be missing, and a counter that goes down reads as one that began again
            failures.add(gone[0].failures());
            connections.add(gone[0].connections());
        }
    }

    // ---------------------------------------------------------------- being told and waiting

    @Override public void follow(String prefix, Consumer<List<String>> changed, Runnable lost) {
        installing.lock();
        try {
            if (follower != null) throw new IllegalStateException("somebody follows this Redis already");
            follower = new Follower(prefix, changed, lost);
            links.values().forEach(link -> link.follow(prefix, changed, lost));
        } finally {
            installing.unlock();
        }
    }

    @Override public void failedOver(Runnable then) { failedOver.add(then); }

    @Override public RedisLink.Waiting waiting(Set<RedisLink.Waiting> all) {
        return new RedisLink.Waiting() {
            private Link of;
            private volatile Link.Waits mine;
            private volatile boolean over;

            @Override public Object call(Duration longestWait, Object... command) {
                byte[] bytes = Command.encode(longest, command);
                for (int redirects = 0; ; redirects++) {
                    Link to = route(command);
                    if (over || closed) throw new RedisException("this connection to Redis is closed");
                    if (to != of || mine == null) {
                        drop();
                        of = to;
                        mine = to.waiting(ConcurrentHashMap.newKeySet());
                        if (over) drop();
                    }
                    Link.Waits now = mine;
                    if (now == null) throw new RedisException("this connection to Redis is closed");
                    Object got = now.answer(longestWait, bytes);
                    if (got instanceof Answers.Refused(String text)) {
                        Matcher redirect = REDIRECT.matcher(text);
                        if (redirect.matches() && redirect.group(1).equals("MOVED") && redirects < REDIRECTS) {
                            int slot = Integer.parseInt(redirect.group(2));
                            Address where = address(redirect.group(3).isEmpty() ? to.address().host() : redirect.group(3), Integer.parseInt(redirect.group(4)));
                            if (slot < Keys.SLOTS) moved(slot, where, System.nanoTime() + timeout);
                            continue;
                        }
                        refreshSoon();      // UNBLOCKED, when its server becomes a replica
                        throw Answers.error((Answers.Refused) got);
                    }
                    return Answers.text(got);
                }
            }

            private void drop() {
                Link.Waits now = mine;
                mine = null;
                if (now != null) now.close();
            }

            @Override public void close() {
                over = true;
                all.remove(this);
                drop();
            }
        };
    }

    // ---------------------------------------------------------------- the rest

    @Override public void refuse(Object[] command) {
        view();
        keys.whole(command);
    }

    @Override public boolean connected() {
        View now = view;
        return now != null && now.primaries.stream().allMatch(address -> primary(address).connected());
    }

    @Override public long pending() { return links.values().stream().mapToLong(Link::pending).sum(); }

    @Override public long timeout() { return timeout; }

    @Override public long failures() { return failures.sum() + links.values().stream().mapToLong(Link::failures).sum(); }

    @Override public long connections() { return connections.sum() + links.values().stream().mapToLong(Link::connections).sum(); }

    @Override public long moves() { return moves.sum(); }

    @Override public void close() {
        Thread running;
        lock.lock();
        try {
            closed = true;
            running = refresher;
            wanted.signalAll();
            refreshed.signalAll();
        } finally {
            lock.unlock();
        }
        if (running != null) running.interrupt();
        links.values().forEach(Link::close);
    }
}
