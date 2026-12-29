package io.github.b077as.summer.redis;

import io.github.b077as.summer.core.RedisLink;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * What commands are sent through: one server ({@link Link}), or the servers of a {@link Cluster}. Answers come back as
 * {@link Answers} read them, the errors among them included.
 */
interface Backend extends AutoCloseable {
    /** At the start: connects, and says what is wrong. */
    void first();

    /** One command, and its answer. */
    Object ask(Object[] command);

    /** Several at once, and their answers in their order. */
    Object[] together(List<Object[]> commands);

    /** Commands between {@code MULTI} and {@code EXEC}, both included: the answer of each. */
    Object[] atomic(List<Object[]> commands);

    /** The servers that each keep a part of the data: to be asked one by one. */
    List<? extends Backend> parts();

    /** Refuses a command of a user that only one server of several would get. */
    default void refuse(Object[] command) { }

    RedisLink.Waiting waiting(Set<RedisLink.Waiting> all);

    void follow(String prefix, Consumer<List<String>> changed, Runnable lost);

    void failedOver(Runnable then);

    boolean connected();

    /** How many commands have no answer yet. */
    long pending();

    long timeout();

    long failures();

    long connections();

    /** How often another server became a primary. */
    long moves();

    @Override void close();
}
