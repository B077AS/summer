package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Jobs in one table. A write names the version it read, so of all instances that try exactly one succeeds. Times are
 * milliseconds since 1970, by the database's clock.
 *
 * @see JdbcSchedule
 */
@Component
public class JdbcJobStore implements JobStore {
    private static final int TIMEOUT_SECONDS = 10;
    private static final long CLOCK_CHECK_NANOS = 30_000_000_000L;
    private static final String COLUMNS = "name, job_key, due, schedule, data, paused, requested, owner, lease_until, version, "
            + "revision, attempts, last_error, last_start, last_end";

    private interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private final DataSource source;
    /** The caller's connection, when joining its transaction; otherwise null. */
    private final Connection joined;
    private volatile long offset;
    private volatile long checked;

    public JdbcJobStore(DataSource source, @Config("scheduler.jdbc.create-tables") @Default("true") boolean create) {
        this.source = source;
        this.joined = null;
        if (create) {
            create("CREATE TABLE IF NOT EXISTS summer_jobs (name VARCHAR(150) NOT NULL, job_key VARCHAR(200) NOT NULL, due BIGINT, "
                    + "schedule VARCHAR(500), data VARCHAR, paused BOOLEAN NOT NULL, requested BOOLEAN NOT NULL, owner VARCHAR(80), "
                    + "lease_until BIGINT, version BIGINT NOT NULL, revision BIGINT NOT NULL, attempts INT NOT NULL, "
                    + "last_error VARCHAR(1000), last_start BIGINT, last_end BIGINT, PRIMARY KEY (name, job_key))");
            create("CREATE INDEX IF NOT EXISTS summer_jobs_due ON summer_jobs (due)");
        }
        readClock();
    }

    private JdbcJobStore(JdbcJobStore from, Connection joined) {
        this.source = from.source;
        this.joined = joined;
        this.offset = from.offset;
        this.checked = from.checked;
    }

    @Override public JobStore on(Connection connection) { return new JdbcJobStore(this, connection); }

    @Override public Instant now() {
        if (System.nanoTime() - checked > CLOCK_CHECK_NANOS && joined == null) readClock();
        return Instant.ofEpochMilli(System.currentTimeMillis() + offset);
    }

    /** How far the database's clock is from ours. Asked now and then, not on every call. */
    private void readClock() {
        offset = with(connection -> {
            long before = System.currentTimeMillis();
            try (PreparedStatement statement = prepare(connection, "SELECT CURRENT_TIMESTAMP"); ResultSet rows = statement.executeQuery()) {
                rows.next();
                long database = rows.getObject(1, OffsetDateTime.class).toInstant().toEpochMilli();
                return database - (before + System.currentTimeMillis()) / 2;
            }
        });
        checked = System.nanoTime();
    }

    @Override public Optional<JobRow> read(String name, String key) {
        return select("name = ? AND job_key = ?", 0, name, key).stream().findFirst();
    }

    @Override public boolean insert(JobRow row) {
        return with(connection -> {
            // in a transaction of the caller's, a duplicate must not spoil it: PostgreSQL would refuse all that follows
            Savepoint before = connection.getAutoCommit() ? null : connection.setSavepoint();
            try {
                update(connection, "INSERT INTO summer_jobs (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        row.name(), row.key(), millis(row.due()), row.schedule(), row.data(), row.paused(), row.requested(), row.owner(),
                        millis(row.leaseUntil()), row.version(), row.revision(), row.attempts(), row.lastError(), millis(row.lastStart()),
                        millis(row.lastEnd()));
                if (before != null) connection.releaseSavepoint(before);
                return true;
            } catch (SQLException e) {
                if (before != null) connection.rollback(before);
                if (e.getSQLState() != null && e.getSQLState().startsWith("23")) return false;
                throw e;
            }
        });
    }

    @Override public boolean replace(JobRow row) {
        return write("UPDATE summer_jobs SET due = ?, schedule = ?, data = ?, paused = ?, requested = ?, owner = ?, lease_until = ?, "
                        + "version = version + 1, revision = ?, attempts = ?, last_error = ?, last_start = ?, last_end = ? "
                        + "WHERE name = ? AND job_key = ? AND version = ?",
                millis(row.due()), row.schedule(), row.data(), row.paused(), row.requested(), row.owner(), millis(row.leaseUntil()),
                row.revision(), row.attempts(), row.lastError(), millis(row.lastStart()), millis(row.lastEnd()),
                row.name(), row.key(), row.version());
    }

    @Override public boolean delete(JobRow row) {
        return write("DELETE FROM summer_jobs WHERE name = ? AND job_key = ? AND version = ?", row.name(), row.key(), row.version());
    }

    /** One row or none. A database set to stricter isolation reports a lost race as an error: that is a "none" too. */
    private boolean write(String sql, Object... values) {
        return with(connection -> {
            try {
                return update(connection, sql, values) == 1;
            } catch (SQLException e) {
                if (joined == null && e.getSQLState() != null && e.getSQLState().startsWith("40")) return false;
                throw e;
            }
        });
    }

    @Override public List<JobRow> controls(Collection<String> names) {
        if (names.isEmpty()) return List.of();
        return select("job_key = '' AND name IN " + marks(names), 0, names.toArray());
    }

    @Override public List<JobRow> due(Collection<String> names, Instant now, int limit) {
        if (names.isEmpty()) return List.of();
        List<Object> values = new ArrayList<>(names);
        values.add(millis(now));
        values.add(millis(now));
        return select("name IN " + marks(names) + " AND due <= ? AND (owner IS NULL OR lease_until <= ?) ORDER BY due", limit,
                values.toArray());
    }

    @Override public Optional<Instant> nextDue(Collection<String> names, Instant now) {
        if (names.isEmpty()) return Optional.empty();
        List<Object> values = new ArrayList<>();
        values.add(millis(now));
        values.addAll(names);
        values.add(millis(now));
        values.add(millis(now));
        String sql = "SELECT MIN(CASE WHEN owner IS NULL OR lease_until <= ? THEN due ELSE lease_until END) FROM summer_jobs "
                + "WHERE name IN " + marks(names) + " AND due IS NOT NULL "
                + "AND (CASE WHEN owner IS NULL OR lease_until <= ? THEN due ELSE lease_until END) > ?";
        return with(connection -> {
            try (PreparedStatement statement = prepare(connection, sql, values.toArray()); ResultSet rows = statement.executeQuery()) {
                rows.next();
                return Optional.ofNullable(instant(rows, 1));
            }
        });
    }

    @Override public List<JobRow> rows(String name) { return select("name = ?", 0, name); }

    @Override public void rename(String from, String to) {
        with(connection -> update(connection, "UPDATE summer_jobs SET name = ? WHERE name = ? AND NOT EXISTS "
                + "(SELECT 1 FROM summer_jobs WHERE name = ?)", to, from, to));
    }

    private List<JobRow> select(String where, int limit, Object... values) {
        return with(connection -> {
            try (PreparedStatement statement = prepare(connection, "SELECT " + COLUMNS + " FROM summer_jobs WHERE " + where, values)) {
                if (limit > 0) statement.setMaxRows(limit);
                try (ResultSet rows = statement.executeQuery()) {
                    List<JobRow> out = new ArrayList<>();
                    while (rows.next()) {
                        out.add(new JobRow(rows.getString(1), rows.getString(2), instant(rows, 3), rows.getString(4), rows.getString(5),
                                rows.getBoolean(6), rows.getBoolean(7), rows.getString(8), instant(rows, 9), rows.getLong(10),
                                rows.getLong(11), rows.getInt(12), rows.getString(13), instant(rows, 14), instant(rows, 15)));
                    }
                    return out;
                }
            }
        });
    }

    private <T> T with(Work<T> work) {
        try {
            if (joined != null) return work.run(joined);
            try (Connection connection = source.getConnection()) {
                if (!connection.getAutoCommit()) connection.setAutoCommit(true);
                return work.run(connection);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("scheduler: the database failed", e);
        }
    }

    /** Two instances starting together may both try to create. */
    private void create(String sql) {
        with(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute(sql);
            } catch (SQLException e) {
                try (PreparedStatement check = prepare(connection, "SELECT 1 FROM summer_jobs WHERE 1 = 0")) {
                    check.executeQuery().close();   // throws if it is not there
                }
            }
            return null;
        });
    }

    private static int update(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, values)) {
            return statement.executeUpdate();
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(TIMEOUT_SECONDS);
        for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
        return statement;
    }

    private static String marks(Collection<String> names) { return "(?" + ", ?".repeat(names.size() - 1) + ")"; }

    private static Long millis(Instant at) { return at == null ? null : at.toEpochMilli(); }

    private static Instant instant(ResultSet rows, int column) throws SQLException {
        long millis = rows.getLong(column);
        return rows.wasNull() ? null : Instant.ofEpochMilli(millis);
    }
}
