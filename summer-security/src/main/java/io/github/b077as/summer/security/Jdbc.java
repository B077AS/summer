package io.github.b077as.summer.security;

import io.github.b077as.summer.core.CurrentTransaction;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;

/** The little of JDBC that the stores need. A database that fails makes the request fail: nobody is let in on a guess. */
final class Jdbc {
    private static final int TIMEOUT_SECONDS = 10;
    private static final int TRIES = 5;

    interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    interface Row<T> {
        T read(ResultSet rows) throws SQLException;
    }

    private final DataSource source;

    Jdbc(DataSource source) { this.source = source; }

    /**
     * For work that only reads. In a transaction that keeps other connections from writing it is done on that one's, to see what
     * was written there.
     */
    <T> T read(Work<T> work) {
        CurrentTransaction tx = CurrentTransaction.get();
        Connection held = tx == null ? null : tx.held(source, Connection.class);
        return held == null ? with(work, null) : on(held, tx, work);
    }

    /**
     * For work that writes, and whose answer is needed. It stays whatever becomes of a transaction around it: on SQLite, where it
     * has to be part of that one, it is done again if that is rolled back.
     */
    <T> T with(Work<T> work) {
        CurrentTransaction tx = CurrentTransaction.get();
        Connection held = tx == null || tx.readOnly() ? null : tx.held(source, Connection.class);
        return with(work, held);
    }

    /** As {@link #with(Work)} for work without an answer: inside a transaction that only reads it waits for the end of it. */
    void change(Work<?> work) {
        CurrentTransaction tx = CurrentTransaction.get();
        if (tx != null && tx.readOnly() && tx.held(source, Connection.class) != null) tx.onEnd(source, kept -> with(work));
        else with(work);
    }

    private <T> T with(Work<T> work, Connection held) {
        if (held != null) {
            CurrentTransaction tx = CurrentTransaction.get();
            T answer = on(held, tx, work);
            tx.onEnd(source, kept -> {
                if (!kept) with(work);
            });
            return answer;
        }
        try (Connection connection = source.getConnection()) {
            if (!connection.getAutoCommit()) connection.setAutoCommit(true);
            return work.run(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("security: the database failed", e);
        }
    }

    private <T> T on(Connection held, CurrentTransaction tx, Work<T> work) {
        try {
            return work.run(held);
        } catch (SQLException e) {
            tx.failed(source, e);
            throw new IllegalStateException("security: the database failed", e);
        }
    }

    /**
     * One statement, which is a transaction of its own. One that the database gave up for another (a deadlock, which MySQL and
     * MariaDB find where two insert a key that was just deleted) has done nothing, so it is asked again.
     */
    static int update(Connection connection, String sql, Object... values) throws SQLException {
        for (int tries = 1; ; tries++) {
            try (PreparedStatement statement = prepare(connection, sql, values); var _ = limited(statement)) {
                return statement.executeUpdate();
            } catch (SQLException e) {
                if (tries == TRIES || !gaveUp(e)) throw e;
                LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(1_000_000, 10_000_000L * tries));
            }
        }
    }

    /** Not every state in 40: 40003 says that nobody knows whether it was done. */
    private static boolean gaveUp(SQLException e) { return "40001".equals(e.getSQLState()) || "40P01".equals(e.getSQLState()); }

    static <T> List<T> query(Connection connection, String sql, Row<T> row, Object... values) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, values); var _ = limited(statement); ResultSet rows = statement.executeQuery()) {
            List<T> out = new ArrayList<>();
            while (rows.next()) out.add(row.read(rows));
            return out;
        }
    }

    /** True when the row went in, false when one with that key is there already. */
    static boolean insert(Connection connection, String sql, Object... values) throws SQLException {
        try {
            update(connection, sql, values);
            return true;
        } catch (SQLException e) {
            if (duplicate(e)) return false;
            throw e;
        }
    }

    /** SQLite's driver gives no state, only words. */
    private static boolean duplicate(SQLException e) {
        return e.getSQLState() != null ? e.getSQLState().startsWith("23") : e.getMessage() != null && e.getMessage().contains("UNIQUE constraint failed");
    }

    private interface Limited extends AutoCloseable {
        @Override void close() throws SQLException;
    }

    /** Until closed: H2 has one limit for the whole connection, and the application's queries come after ours on it. */
    private static Limited limited(Statement statement) throws SQLException {
        int before = statement.getQueryTimeout();
        statement.setQueryTimeout(TIMEOUT_SECONDS);
        return () -> statement.setQueryTimeout(before);
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
        return statement;
    }

    /**
     * {@code CREATE TABLE IF NOT EXISTS}, which two instances starting together may still both try. {@code indexed} are the
     * columns, other than the key, that rows are looked up by.
     */
    void create(String table, String columns, String... indexed) {
        with(connection -> {
            String options = options(connection);
            StringBuilder keys = new StringBuilder();
            if (!options.isEmpty()) for (String column : indexed) keys.append(", KEY ").append(table).append('_').append(column).append(" (").append(column).append(')');
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE IF NOT EXISTS " + table + " (" + columns + keys + ")" + options);
                if (options.isEmpty()) for (String column : indexed) {
                    statement.execute("CREATE INDEX IF NOT EXISTS " + table + "_" + column + " ON " + table + " (" + column + ")");
                }
            } catch (SQLException e) {
                query(connection, "SELECT 1 FROM " + table + " WHERE 1 = 0", rows -> 1);   // throws if it is not there
            }
            return null;
        });
    }

    /**
     * MySQL and MariaDB hold "Ann" and "ann" to be one, unless told otherwise: one user would get the other's sessions and second
     * factor. Empty for the others.
     */
    private static String options(Connection connection) throws SQLException {
        String name = connection.getMetaData().getDatabaseProductName();
        // MySQL's driver calls MariaDB MySQL, and has the truth in the version
        String product = (name + " " + connection.getMetaData().getDatabaseProductVersion()).toLowerCase(Locale.ROOT);
        String exact = " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=";
        if (product.contains("mariadb")) return exact + "utf8mb4_nopad_bin";
        if (product.startsWith("mysql")) return exact + "utf8mb4_0900_bin";
        if (product.startsWith("postgresql") || product.startsWith("h2") || product.startsWith("sqlite")) return "";
        throw new IllegalStateException("security: security.store=database works with PostgreSQL, MySQL, MariaDB, SQLite and H2, not with " + name);
    }
}
