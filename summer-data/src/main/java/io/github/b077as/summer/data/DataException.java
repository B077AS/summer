package io.github.b077as.summer.data;

import java.sql.BatchUpdateException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.regex.Pattern;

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

    /** A {@link Link} that would point nowhere: the row it names does not exist, or a row that others point to was to be deleted. */
    public static final class BrokenLink extends DataException {
        private static final long serialVersionUID = 1L;

        BrokenLink(String message, Throwable cause) { super(message, cause); }
    }

    /** MySQL and MariaDB quote the value that was there already, and no setting stops them. */
    private static final Pattern DUPLICATE_VALUE = Pattern.compile("(?s)Duplicate entry '.*' for key");

    /** The same error without the value, so that a logged stack trace does not have it either. */
    private static SQLException withoutValue(SQLException e) {
        if (e.getMessage() == null || !DUPLICATE_VALUE.matcher(e.getMessage()).find()) return e;
        SQLException clean = new SQLException(DUPLICATE_VALUE.matcher(e.getMessage()).replaceAll("Duplicate entry for key"),
                e.getSQLState(), e.getErrorCode());
        clean.setStackTrace(e.getStackTrace());
        return clean;
    }

    /** A batch's own message has the values in it; what the database said is behind it. */
    private static SQLException behind(SQLException e) {
        if (!(e instanceof BatchUpdateException)) return e;
        return e.getNextException() != null ? e.getNextException() : e.getCause() instanceof SQLException why ? why : e;
    }

    /** Whether the statement was ended before it was done. Each driver says it in its own way. */
    static boolean stopped(SQLException given) {
        SQLException e = behind(given);
        return e instanceof SQLTimeoutException || "57014".equals(e.getSQLState())
                || "70100".equals(e.getSQLState()) && (e.getErrorCode() == 1317 || e.getErrorCode() == 1969)
                || e.getMessage() != null && e.getMessage().contains("SQLITE_INTERRUPT");
    }

    static DataException stopped(String sql, String limit, SQLException given) {
        SQLException e = behind(given);
        return new DataException("stopped, " + limit + ": " + e.getMessage() + " in: " + sql, e);
    }

    static DataException of(String sql, SQLException e) {
        e = behind(e);
        e = withoutValue(e);
        String message = e.getMessage() + " in: " + sql;
        boolean duplicate = "23505".equals(e.getSQLState())
                // MySQL and MariaDB use one state for every broken constraint: the code tells
                || "23000".equals(e.getSQLState()) && (e.getErrorCode() == 1062 || e.getErrorCode() == 1586)
                || e.getMessage() != null && e.getMessage().contains("UNIQUE constraint failed")
                || e.getMessage() != null && e.getMessage().contains("PRIMARY KEY constraint failed");
        if (duplicate) return new Duplicate(message, e);
        boolean link = "23503".equals(e.getSQLState()) || "23001".equals(e.getSQLState()) || "23506".equals(e.getSQLState())
                || "23000".equals(e.getSQLState()) && java.util.Set.of(1451, 1452, 1216, 1217).contains(e.getErrorCode())
                || e.getMessage() != null && e.getMessage().contains("FOREIGN KEY constraint failed");
        return link ? new BrokenLink(message, e) : new DataException(message, e);
    }
}
