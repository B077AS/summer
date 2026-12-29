package io.github.b077as.summer.core;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * For modules, not for applications: the Redis of the application, which {@code summer-redis} connects to. Shared events, the
 * cache and the stores of {@code summer-security} keep things in it without knowing that module.
 * <p>
 * An answer is a {@code String}, {@code Long}, {@code Double}, {@code Boolean}, {@code List}, {@code Map} or null.
 */
public interface RedisLink {
    /** It could not be reached, did not answer in time, or refused a command. */
    class Failure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public Failure(String message) { super(message); }

        public Failure(String message, Throwable cause) { super(message, cause); }
    }

    /** The key under which something of this name is kept: with {@code redis.prefix} before it. */
    String key(String name);

    /** Sends one command and waits for its answer. */
    Object call(Object... command);

    /** Sends these commands together. The answers, in their order; the first error among them is thrown. */
    List<Object> together(List<Object[]> commands);

    /** Runs a script, which nothing else happens in between of. */
    Object script(String lua, List<String> keys, Object... arguments);

    /** A connection of its own, for commands that wait for something. */
    Waiting waiting();

    /** What {@link #waiting} gives. For one thread at a time. */
    interface Waiting extends AutoCloseable {
        /** @param longest how long the command itself waits */
        Object call(Duration longest, Object... command);

        /** From any thread: a call that waits ends with a {@link Failure}. */
        @Override void close();
    }

    /**
     * Has the server say which keys are changed by others, or have expired. One follower for each Redis. In a Cluster each of its
     * servers says it, on a thread of its own.
     *
     * @param prefix  what the keys begin with, {@link #key} included
     * @param changed gets them, on the thread that the answers of that server come on: it must be quick
     * @param lost    changes may have been missed. Called before anything else is sent on a new connection
     */
    void follow(String prefix, Consumer<List<String>> changed, Runnable lost);

    /**
     * Calls {@code then} when the server behind this one is another than before, as after a failover: what was written last may be
     * missing on it. Called before anything is sent to the new one.
     */
    void failedOver(Runnable then);

    /**
     * Every key that fits the pattern, a few at a time: {@code SCAN}, on each server of a Cluster. A key can come twice.
     */
    void scan(String pattern, Consumer<List<String>> found);

    /** Whether there is a connection right now. */
    boolean connected();

    /** Says that {@code what} keeps things here that must not be dropped to make room. If this server may do that, it is said at the start. */
    void lasting(String what);
}
