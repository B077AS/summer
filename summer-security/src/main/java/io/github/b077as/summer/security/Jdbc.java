package io.github.b077as.summer.security;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** The little of JDBC that the two stores need. A database that fails makes the request fail: nobody is let in on a guess. */
final class Jdbc {
    private static final int TIMEOUT_SECONDS = 10;

    interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    interface Row<T> {
        T read(ResultSet rows) throws SQLException;
    }

    private final DataSource source;

    Jdbc(DataSource source) { this.source = source; }

    <T> T with(Work<T> work) {
        try (Connection connection = source.getConnection()) {
            if (!connection.getAutoCommit()) connection.setAutoCommit(true);
            return work.run(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("security: the database failed", e);
        }
    }

    static int update(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, values)) {
            return statement.executeUpdate();
        }
    }

    static <T> List<T> query(Connection connection, String sql, Row<T> row, Object... values) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, values); ResultSet rows = statement.executeQuery()) {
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
            if (e.getSQLState() != null && e.getSQLState().startsWith("23")) return false;
            throw e;
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(TIMEOUT_SECONDS);
        for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
        return statement;
    }

    /** {@code CREATE TABLE IF NOT EXISTS}, which two instances starting together may still both try. */
    void create(String table, String columns) {
        with(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE IF NOT EXISTS " + table + " (" + columns + ")");
            } catch (SQLException e) {
                query(connection, "SELECT 1 FROM " + table + " WHERE 1 = 0", rows -> 1);   // throws if it is not there
            }
            return null;
        });
    }
}
