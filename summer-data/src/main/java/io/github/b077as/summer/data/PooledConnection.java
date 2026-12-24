package io.github.b077as.summer.data;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executor;

/** What the pool hands out: a connection whose {@code close} gives it back. */
final class PooledConnection implements Connection {
    private final Pool pool;
    final Pool.Physical physical;
    final String thread = Thread.currentThread().toString();
    final long since = System.nanoTime();
    boolean readOnlyChanged;
    /** It was told something that the next one to have it must not inherit, and that cannot be taken back alike on every driver. */
    boolean altered;
    Integer isolation;
    private final List<Statement> statements = new ArrayList<>(2);
    private int prune = 64;
    private volatile boolean closed;

    PooledConnection(Pool pool, Pool.Physical physical) {
        this.pool = pool;
        this.physical = physical;
    }

    private Connection altering() throws SQLException {
        altered = true;
        return open();
    }

    private Connection open() throws SQLException {
        if (closed) throw new SQLException("this connection was closed");
        return physical.connection();
    }

    /** Remembered, to be closed with the connection. Those closed by then are let go, or a long transaction would collect them all. */
    private <S extends Statement> S kept(S statement) throws SQLException {
        if (statements.size() >= prune) {
            for (var all = statements.iterator(); all.hasNext(); ) if (all.next().isClosed()) all.remove();
            prune = Math.max(64, statements.size() * 2);
        }
        statements.add(statement);
        return statement;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        pool.giveBack(this, statements);
    }

    @Override public boolean isClosed() throws SQLException { return closed || physical.connection().isClosed(); }

    @Override public void setReadOnly(boolean readOnly) throws SQLException {
        open().setReadOnly(readOnly);
        readOnlyChanged = true;
    }

    @Override public void setTransactionIsolation(int level) throws SQLException {
        if (isolation == null) isolation = open().getTransactionIsolation();
        open().setTransactionIsolation(level);
    }

    @Override public <T> T unwrap(Class<T> type) throws SQLException { return type.isInstance(this) ? type.cast(this) : open().unwrap(type); }

    @Override public boolean isWrapperFor(Class<?> type) throws SQLException { return type.isInstance(this) || open().isWrapperFor(type); }

    @Override public Statement createStatement() throws SQLException { return kept(open().createStatement()); }
    @Override public Statement createStatement(int a, int b) throws SQLException { return kept(open().createStatement(a, b)); }
    @Override public Statement createStatement(int a, int b, int c) throws SQLException { return kept(open().createStatement(a, b, c)); }
    @Override public PreparedStatement prepareStatement(String sql) throws SQLException { return kept(open().prepareStatement(sql)); }
    @Override public PreparedStatement prepareStatement(String sql, int a) throws SQLException { return kept(open().prepareStatement(sql, a)); }
    @Override public PreparedStatement prepareStatement(String sql, int a, int b) throws SQLException { return kept(open().prepareStatement(sql, a, b)); }
    @Override public PreparedStatement prepareStatement(String sql, int a, int b, int c) throws SQLException { return kept(open().prepareStatement(sql, a, b, c)); }
    @Override public PreparedStatement prepareStatement(String sql, int[] a) throws SQLException { return kept(open().prepareStatement(sql, a)); }
    @Override public PreparedStatement prepareStatement(String sql, String[] a) throws SQLException { return kept(open().prepareStatement(sql, a)); }
    @Override public CallableStatement prepareCall(String sql) throws SQLException { return kept(open().prepareCall(sql)); }
    @Override public CallableStatement prepareCall(String sql, int a, int b) throws SQLException { return kept(open().prepareCall(sql, a, b)); }
    @Override public CallableStatement prepareCall(String sql, int a, int b, int c) throws SQLException { return kept(open().prepareCall(sql, a, b, c)); }
    @Override public String nativeSQL(String sql) throws SQLException { return open().nativeSQL(sql); }
    @Override public void setAutoCommit(boolean on) throws SQLException { open().setAutoCommit(on); }
    @Override public boolean getAutoCommit() throws SQLException { return open().getAutoCommit(); }
    @Override public void commit() throws SQLException { open().commit(); }
    @Override public void rollback() throws SQLException { open().rollback(); }
    @Override public void rollback(Savepoint s) throws SQLException { open().rollback(s); }
    @Override public Savepoint setSavepoint() throws SQLException { return open().setSavepoint(); }
    @Override public Savepoint setSavepoint(String name) throws SQLException { return open().setSavepoint(name); }
    @Override public void releaseSavepoint(Savepoint s) throws SQLException { open().releaseSavepoint(s); }
    @Override public DatabaseMetaData getMetaData() throws SQLException { return open().getMetaData(); }
    @Override public boolean isReadOnly() throws SQLException { return open().isReadOnly(); }
    @Override public void setCatalog(String catalog) throws SQLException { altering().setCatalog(catalog); }
    @Override public String getCatalog() throws SQLException { return open().getCatalog(); }
    @Override public void setSchema(String schema) throws SQLException { altering().setSchema(schema); }
    @Override public String getSchema() throws SQLException { return open().getSchema(); }
    @Override public int getTransactionIsolation() throws SQLException { return open().getTransactionIsolation(); }
    @Override public SQLWarning getWarnings() throws SQLException { return open().getWarnings(); }
    @Override public void clearWarnings() throws SQLException { open().clearWarnings(); }
    @Override public Map<String, Class<?>> getTypeMap() throws SQLException { return open().getTypeMap(); }
    @Override public void setTypeMap(Map<String, Class<?>> map) throws SQLException { altering().setTypeMap(map); }
    @Override public void setHoldability(int holdability) throws SQLException { altering().setHoldability(holdability); }
    @Override public int getHoldability() throws SQLException { return open().getHoldability(); }
    @Override public Clob createClob() throws SQLException { return open().createClob(); }
    @Override public Blob createBlob() throws SQLException { return open().createBlob(); }
    @Override public NClob createNClob() throws SQLException { return open().createNClob(); }
    @Override public SQLXML createSQLXML() throws SQLException { return open().createSQLXML(); }
    @Override public boolean isValid(int timeout) throws SQLException { return open().isValid(timeout); }
    @Override public String getClientInfo(String name) throws SQLException { return open().getClientInfo(name); }
    @Override public Properties getClientInfo() throws SQLException { return open().getClientInfo(); }
    @Override public void setClientInfo(String name, String value) throws SQLClientInfoException {
        try {
            altering().setClientInfo(name, value);
        } catch (SQLClientInfoException e) {
            throw e;
        } catch (SQLException e) {
            throw new SQLClientInfoException(e.getMessage(), Map.of(), e);
        }
    }
    @Override public void setClientInfo(Properties properties) throws SQLClientInfoException {
        try {
            altering().setClientInfo(properties);
        } catch (SQLClientInfoException e) {
            throw e;
        } catch (SQLException e) {
            throw new SQLClientInfoException(e.getMessage(), Map.of(), e);
        }
    }
    @Override public Array createArrayOf(String type, Object[] elements) throws SQLException { return open().createArrayOf(type, elements); }
    @Override public Struct createStruct(String type, Object[] attributes) throws SQLException { return open().createStruct(type, attributes); }
    @Override public void abort(Executor executor) throws SQLException { open().abort(executor); }
    @Override public void setNetworkTimeout(Executor executor, int millis) throws SQLException { altering().setNetworkTimeout(executor, millis); }
    @Override public int getNetworkTimeout() throws SQLException { return open().getNetworkTimeout(); }
}
