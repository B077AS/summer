package io.github.b077as.summer.data;

import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** {@code LISTEN}. Apart, because it needs PostgreSQL's driver, which an application on another database does not have. */
final class PostgresSignals {
    private static final int WAIT_MILLIS = 5_000;
    private static final long CHECK_NANOS = TimeUnit.SECONDS.toNanos(20);

    private PostgresSignals() { }

    /** Until the connection fails, which it does when the thread is interrupted. */
    static void listen(Connection connection, String channel, Runnable ready, Consumer<String> heard) throws SQLException {
        PGConnection postgres = connection.unwrap(PGConnection.class);
        try (Statement statement = connection.createStatement()) {
            statement.execute("LISTEN " + postgres.escapeIdentifier(channel));
        }
        ready.run();
        long checked = System.nanoTime();
        while (!Thread.currentThread().isInterrupted()) {
            PGNotification[] signals = postgres.getNotifications(WAIT_MILLIS);
            if (signals != null) for (PGNotification signal : signals) heard.accept(signal.getParameter());
            if (System.nanoTime() - checked > CHECK_NANOS) {        // a connection that is gone looks like one that is silent
                if (!connection.isValid(5)) throw new SQLException("the connection that listens is gone");
                checked = System.nanoTime();
            }
        }
    }
}
