package io.github.b077as.summer.processor;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.logging.Logger;

/**
 * A database for the tests: H2 in memory, or the one {@code -Dsummer.test.jdbc=jdbc:postgresql://...?user=..&password=..}
 * names. Public, because the applications the tests compile use it.
 */
public final class TestDb implements DataSource {
    private final String url;

    private TestDb(String url) { this.url = url; }

    /**
     * A database of its own for each call, or the shared real one without our tables. {@code -Dsummer.test.stores=<url>} is any
     * database, for the tests of what {@code security.store=database} keeps.
     */
    public static String fresh() { return fresh(System.getProperty("summer.test.stores", System.getProperty("summer.test.jdbc"))); }

    static String fresh(String real) {
        if (real == null) return "jdbc:h2:mem:t" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection c = DriverManager.getConnection(real)) {
            for (String table : new String[]{"sessions", "user_versions", "login_counts", "devices", "refresh", "limits", "rates", "factors", "recovery", "resets"}) {
                c.createStatement().execute("DROP TABLE IF EXISTS summer_" + table);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return real;
    }

    public static DataSource at(String url) { return new TestDb(url); }

    /** The URL of the server a test of this kind needs, or null: {@code summer.test.jdbc} is PostgreSQL. */
    static String server(String kind) {
        return System.getProperty("summer.test." + (kind.equals("postgres") ? "jdbc" : kind));
    }

    @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url); }

    @Override public Connection getConnection(String user, String password) throws SQLException { return getConnection(); }

    @Override public PrintWriter getLogWriter() { return null; }

    @Override public void setLogWriter(PrintWriter out) { }

    @Override public void setLoginTimeout(int seconds) { }

    @Override public int getLoginTimeout() { return 0; }

    @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }

    @Override public <T> T unwrap(Class<T> type) throws SQLException { throw new SQLException("no"); }

    @Override public boolean isWrapperFor(Class<?> type) { return false; }
}
