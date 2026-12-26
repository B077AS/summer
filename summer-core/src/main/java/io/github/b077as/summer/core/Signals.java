package io.github.b077as.summer.core;

import java.util.function.Consumer;

/**
 * For modules, not for applications: a {@code DataSource} whose database can tell a client that something happened, instead of being
 * asked again and again.
 */
public interface Signals {
    /**
     * Listens on a connection of its own until it fails or the thread, a virtual one, is interrupted.
     *
     * @param ready runs once it listens
     * @param heard gets the text of each signal
     * @return false, at once, if this database has nothing of the kind
     */
    boolean listen(String channel, Runnable ready, Consumer<String> heard) throws Exception;

    /** Tells everyone who listens. Only for a database that {@link #listen} works with. */
    void signal(String channel, String text) throws Exception;
}
