package io.github.b077as.summer.data;

import java.sql.SQLException;

/**
 * The database refused or could not be reached. The message has the SQL, and the bound values are not added to it. A
 * database's own message can still quote one: H2 does, PostgreSQL is told not to.
 */
public class DataException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public DataException(String message) { super(message); }

    public DataException(String message, Throwable cause) { super(message, cause); }

    /** The database's five character code, or null. */
    public String state() { return getCause() instanceof SQLException e ? e.getSQLState() : null; }

    /** Someone else saved the row first. See {@link Version}. */
    public static final class Conflict extends DataException {
        private static final long serialVersionUID = 1L;

        Conflict(String message) { super(message); }
    }

    /** A value that has to be unique already exists. */
    public static final class Duplicate extends DataException {
        private static final long serialVersionUID = 1L;

        Duplicate(String message, Throwable cause) { super(message, cause); }
    }

    static DataException of(String sql, SQLException e) {
        String message = e.getMessage() + " in: " + sql;
        boolean duplicate = "23505".equals(e.getSQLState())
                || e.getMessage() != null && e.getMessage().contains("UNIQUE constraint failed")
                || e.getMessage() != null && e.getMessage().contains("PRIMARY KEY constraint failed");
        return duplicate ? new Duplicate(message, e) : new DataException(message, e);
    }
}
