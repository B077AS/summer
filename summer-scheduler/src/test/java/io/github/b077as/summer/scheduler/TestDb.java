package io.github.b077as.summer.scheduler;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.logging.Logger;

/** Connections by URL, unpooled. */
public final class TestDb implements DataSource {
    private final String url;

    public TestDb(String url) { this.url = url; }

    static String h2() { return "jdbc:h2:mem:s" + System.nanoTime() + ";DB_CLOSE_DELAY=-1"; }

    /** {@code -Dsummer.test.jdbc=jdbc:postgresql://...?user=..&password=..}, or null. */
    static String real() { return System.getProperty("summer.test.jdbc"); }

    static void drop(String url) {
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS summer_jobs");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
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
