package io.github.b077as.summer.redis;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * One connection that everybody uses at once. Whoever comes first writes, and takes along what others have added meanwhile;
 * one thread reads the answers, which come in the order of the commands. The reading thread is a platform thread: on Windows, two
 * virtual ones that read and write one socket can miss each other's events (JDK-8334574).
 */
final class Line {
    private static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final int MAX_WAITING = 100_000;
    /** After so many rounds, whoever writes for all goes to look for its own answer. */
    private static final int ROUNDS = 32;

    private static final int NEW = 0, SENT = 1, ANSWERED = 2, NOT_SENT = 3, BROKEN = 4;

    static final class Call {
        final Thread who;
        /** One for a command, several for a block of them. */
        final Object[] answers;
        final long deadline;
        /** Only the reading thread's. */
        int got;
        long sentAt;
        volatile int state = NEW;

        Call(Thread who, int answers, long deadline) {
            this.who = who;
            this.answers = new Object[answers];
            this.deadline = deadline;
        }

        void end(int state) {
            this.state = state;
            if (who != null) LockSupport.unpark(who);
        }
    }

    /** The connection ended before the command was sent: it can go over the next one. */
    static final class NotSent extends Exception {
        private static final long serialVersionUID = 1L;

        NotSent() { super(null, null, false, false); }
    }

    private final Socket tcp;
    private final long timeout;
    private final OutputStream out;
    private final Answers in;
    private final Consumer<List<Object>> pushed;
    private final Runnable ended;

    private final ReentrantLock lock = new ReentrantLock();
    private byte[] gathered = new byte[1 << 14];
    private byte[] spare = new byte[1 << 14];
    private int size;
    private List<Call> calls = new ArrayList<>();
    private List<Call> spareCalls = new ArrayList<>();
    private boolean writing;
    private boolean closed;
    private volatile long asked;

    private final ConcurrentLinkedQueue<Call> waiting = new ConcurrentLinkedQueue<>();
    private volatile long answered;
    /** Since when somebody is writing, or 0. */
    private volatile long writingSince;
    /** When a question was sent that no thread waits for, or 0. */
    private volatile long pinged;
    private volatile Throwable why;
    /** Where it leads. */
    volatile Address to;
    /** Of the primary it leads to, as Sentinel counts them. */
    volatile long epoch;
    /** Whether the server says on it what others change. */
    volatile boolean followed;
    /** Whether {@link #check} is called again and again. It wakes who has waited too long, which spares each call a timer of its own. */
    volatile boolean watched;

    /**
     * @param tcp    closed to end it: closing a TLS socket can wait for a thread that writes
     * @param socket the same, or the TLS one over it
     * @param timeout how long an answer may take
     * @param pushed gets what comes without being asked
     * @param ended  called once, when it is over
     */
    Line(Socket tcp, Socket socket, int longest, long timeout, Consumer<List<Object>> pushed, Runnable ended, String name) throws IOException {
        this.tcp = tcp;
        this.timeout = timeout;
        this.out = socket.getOutputStream();
        this.in = new Answers(socket.getInputStream(), longest);
        this.pushed = pushed;
        this.ended = ended;
        Thread.ofPlatform().daemon().name(name).start(this::read);
    }

    boolean open() { return why == null; }

    Throwable why() { return why; }

    /** How many commands have no answer yet. */
    long waiting() { return Math.max(0, asked - answered); }

    /**
     * @param command one or more commands, encoded
     * @param answers how many answers come
     * @throws NotSent        if it certainly did not reach the server
     * @throws RedisException if there is no answer: nobody knows what became of it
     */
    Object[] ask(byte[] command, int answers, long deadline) throws NotSent { return await(submit(command, answers, deadline)); }

    /** Sends without waiting: the same thread then asks {@link #await}. So one thread can ask several servers at once. */
    Call submit(byte[] command, int answers, long deadline) throws NotSent {
        Call call = new Call(Thread.currentThread(), answers, deadline);
        if (add(command, call)) write(ROUNDS);
        return call;
    }

    Object[] await(Call call) throws NotSent {
        long deadline = call.deadline;
        boolean interrupted = false;
        try {
            while (call.state < ANSWERED) {
                long left = deadline - System.nanoTime();
                if (left <= 0 || interrupted) throw late(call, interrupted);
                if (watched) LockSupport.park(this);
                else LockSupport.parkNanos(this, left);
                interrupted = Thread.interrupted();
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
        if (call.state == NOT_SENT) throw new NotSent();
        if (call.state == BROKEN) {
            throw new RedisException("the connection to Redis broke before the answer came: the command may have been carried out or not", why);
        }
        return call.answers;
    }

    private RedisException late(Call call, boolean interrupted) {
        if (interrupted) return new RedisException("interrupted while waiting for Redis: the command may have been carried out or not");
        // nothing at all since then: it is not slow, it is gone. A call that waited for the connection for long has not given it the time to say so
        if (call.state == SENT && in.heard - call.sentAt < 0 && System.nanoTime() - call.sentAt > timeout / 2) fail(new IOException("the server does not answer"));
        return new RedisException("Redis did not answer in time (redis.timeout): the command may have been carried out or not");
    }

    /** True if the caller has to write. */
    private boolean add(byte[] command, Call call) throws NotSent {
        lock.lock();
        try {
            if (closed) throw new NotSent();
            if (size + (long) command.length > MAX_BYTES && size > 0 || asked - answered > MAX_WAITING) {
                throw new RedisException("too much waits for Redis already: it does not keep up");
            }
            if (size + command.length > gathered.length) gathered = Arrays.copyOf(gathered, Math.max(gathered.length * 2, size + command.length));
            System.arraycopy(command, 0, gathered, size, command.length);
            size += command.length;
            calls.add(call);
            asked = asked + call.answers.length;
            boolean mine = !writing;
            writing = true;
            return mine;
        } finally {
            lock.unlock();
        }
    }

    private void write(int rounds) {
        try {
            for (int i = 0; ; i++) {
                byte[] bytes;
                int length;
                lock.lock();
                try {
                    if (closed || size == 0) {
                        writing = false;
                        return;
                    }
                    if (i == rounds) {
                        Thread.ofVirtual().name("summer-redis-write").start(() -> write(Integer.MAX_VALUE));
                        return;
                    }
                    bytes = gathered;
                    length = size;
                    gathered = spare;
                    spare = bytes.length > 1 << 20 ? new byte[1 << 14] : bytes;
                    size = 0;
                    long now = System.nanoTime();
                    writingSince = now;
                    for (Call call : calls) {
                        call.sentAt = now;
                        call.state = SENT;
                        waiting.add(call);
                    }
                    List<Call> done = calls;
                    calls = spareCalls;
                    spareCalls = done;
                    done.clear();
                } finally {
                    lock.unlock();
                }
                out.write(bytes, 0, length);
                writingSince = 0;
            }
        } catch (Throwable e) {     // an Error too: nobody else would write
            fail(e);
        }
    }

    private void read() {
        try {
            while (true) {
                Object answer = in.next();
                // RESP3 says with such a message that SUBSCRIBE was done: it is the answer to it
                if (answer instanceof Answers.Push push && (push.content().isEmpty() || !"subscribe".equals(Answers.text(push.content().getFirst())))) {
                    pushed.accept(push.content());
                    continue;
                }
                Call call = waiting.peek();
                if (call == null) throw new IOException("an answer to nothing");
                call.answers[call.got++] = answer;
                answered = answered + 1;     // only this thread changes it
                if (call.got < call.answers.length) continue;
                waiting.poll();
                if (call.who == null) pinged = 0;
                call.end(ANSWERED);
            }
        } catch (Throwable e) {
            fail(e);
        } finally {
            // only this thread takes from the queue: were another to, an answer could go to the call behind the one it is for
            for (Call call = waiting.poll(); call != null; call = waiting.poll()) call.end(BROKEN);
        }
    }

    /** Ends it, once. What was not sent can go over another one; for the rest nobody knows, and the reading thread says so. */
    void fail(Throwable reason) {
        List<Call> unsent;
        lock.lock();
        try {
            if (closed) return;
            closed = true;
            why = reason;
            unsent = calls;
            calls = new ArrayList<>();
            size = 0;
        } finally {
            lock.unlock();
        }
        try {
            tcp.close();
        } catch (IOException e) {
            // it is gone either way
        }
        ended.run();
        for (Call call : unsent) call.end(NOT_SENT);
    }

    /**
     * Called every now and then: ends the connection if the server does not read or does not answer, and asks it something if all
     * was quiet, because a connection can be gone without a word.
     */
    void check(long quiet, byte[] ping) {
        long now = System.nanoTime();
        for (Call call : waiting) wake(call, now);
        lock.lock();
        try {
            for (Call call : calls) wake(call, now);
        } finally {
            lock.unlock();
        }
        long since = writingSince;
        if (since != 0 && now - since > timeout) {
            fail(new IOException("the server does not take what is sent to it"));
            return;
        }
        long asked = pinged;
        if (asked != 0) {
            if (now - asked > timeout && in.heard - asked < 0) fail(new IOException("the server does not answer"));
            return;
        }
        if (now - in.heard < quiet) return;
        pinged = now == 0 ? 1 : now;
        try {
            // in a thread of its own: writing can block, and whoever calls this looks after all the others
            if (add(ping, new Call(null, 1, now + timeout))) Thread.ofVirtual().name("summer-redis-write").start(() -> write(Integer.MAX_VALUE));
        } catch (NotSent | RedisException e) {
            // it is over already
        }
    }

    private static void wake(Call call, long now) {
        if (call.who != null && call.deadline - now <= 0) LockSupport.unpark(call.who);
    }
}
