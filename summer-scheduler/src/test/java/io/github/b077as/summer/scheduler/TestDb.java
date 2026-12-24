package io.github.b077as.summer.scheduler;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.logging.Logger;

/** Connections by URL. A closed one is used again, as with a real pool, until {@link #drop} ends the test's database. */
public final class TestDb implements DataSource {
    private static final Map<String, Deque<Connection>> IDLE = new ConcurrentHashMap<>();
    private final String url;

    public TestDb(String url) { this.url = url; }

    static String h2() { return "jdbc:h2:mem:s" + System.nanoTime() + ";DB_CLOSE_DELAY=-1"; }

    static void drop(String url) {
        Deque<Connection> idle = IDLE.remove(url);
        try {
            if (idle != null) for (Connection c : idle) c.close();
            try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
                s.execute("DROP TABLE IF EXISTS summer_jobs");
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override public Connection getConnection() throws SQLException {
        Deque<Connection> idle = IDLE.computeIfAbsent(url, u -> new ConcurrentLinkedDeque<>());
        Connection ready = idle.poll();
        Connection real = ready != null ? ready : DriverManager.getConnection(url);
        return (Connection) Proxy.newProxyInstance(TestDb.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
            if (method.getName().equals("close")) {
                if (!real.getAutoCommit()) {
                    real.rollback();
                    real.setAutoCommit(true);
                }
                idle.push(real);
                return null;
            }
            try {
                return method.invoke(real, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    @Override public Connection getConnection(String user, String password) throws SQLException { return getConnection(); }

    @Override public PrintWriter getLogWriter() { return null; }

    @Override public void setLogWriter(PrintWriter out) { }

    @Override public void setLoginTimeout(int seconds) { }

    @Override public int getLoginTimeout() { return 0; }

    @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }

    @Override public <T> T unwrap(Class<T> type) throws SQLException { throw new SQLException("no"); }

    @Override public boolean isWrapperFor(Class<?> type) { return false; }
}
