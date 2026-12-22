package io.github.b077as.summer.data;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * For generated code: reads the current row by column name. Null stays null. SQLite has no date or UUID types, so those are
 * read from text there. MySQL and MariaDB keep a moment as a {@code datetime} in UTC.
 */
public final class Cursor {
    private final ResultSet rows;
    private final boolean sqlite;
    private final boolean mysql;
    private final Map<String, Integer> columns = new HashMap<>();

    Cursor(ResultSet rows, boolean sqlite, boolean mysql) throws SQLException {
        this.rows = rows;
        this.sqlite = sqlite;
        this.mysql = mysql;
        ResultSetMetaData meta = rows.getMetaData();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            String name = meta.getColumnLabel(i).toLowerCase(Locale.ROOT);
            if (columns.put(name, i) != null) columns.put(name, -1);
        }
    }

    /** The position of a column, for the other methods. */
    public int column(String name) {
        Integer at = columns.get(name);
        if (at == null) throw new DataException("the result has no column " + name + "; it has " + columns.keySet());
        if (at < 0) throw new DataException("the result has two columns called " + name + ": give one another name with `as`");
        return at;
    }

    /** For a value read into a primitive. */
    public <T> T required(T value, String column) {
        if (value == null) throw new DataException("column " + column + " is null: make the component a boxed type or an Optional");
        return value;
    }

    public String text(int i) throws SQLException { return rows.getString(i); }

    public Boolean bool(int i) throws SQLException {
        boolean value = rows.getBoolean(i);
        return rows.wasNull() ? null : value;
    }

    public Long whole(int i) throws SQLException {
        long value = rows.getLong(i);
        return rows.wasNull() ? null : value;
    }

    public Integer integer(int i) throws SQLException {
        Long value = whole(i);
        return value == null ? null : Math.toIntExact(value);
    }

    public Short small(int i) throws SQLException {
        Long value = whole(i);
        if (value != null && value != value.shortValue()) throw new ArithmeticException("short overflow");
        return value == null ? null : value.shortValue();
    }

    public Byte tiny(int i) throws SQLException {
        Long value = whole(i);
        if (value != null && value != value.byteValue()) throw new ArithmeticException("byte overflow");
        return value == null ? null : value.byteValue();
    }

    public Double number(int i) throws SQLException {
        double value = rows.getDouble(i);
        return rows.wasNull() ? null : value;
    }

    public Float single(int i) throws SQLException {
        Double value = number(i);
        return value == null ? null : value.floatValue();
    }

    public BigDecimal decimal(int i) throws SQLException {
        if (!sqlite) return rows.getBigDecimal(i);
        String value = rows.getString(i);
        return value == null ? null : new BigDecimal(value);
    }

    public byte[] bytes(int i) throws SQLException { return rows.getBytes(i); }

    public UUID uuid(int i) throws SQLException {
        Object value = rows.getObject(i);
        return value == null ? null : value instanceof UUID id ? id : UUID.fromString(value.toString());
    }

    /** SQLite writes "2026-01-31 10:00:00" for its own defaults. */
    private String iso(int i) throws SQLException {
        String value = rows.getString(i);
        return value == null ? null : value.replace(' ', 'T');
    }

    public LocalDate date(int i) throws SQLException {
        if (!sqlite) return rows.getObject(i, LocalDate.class);
        String value = iso(i);
        return value == null ? null : LocalDate.parse(value);
    }

    public LocalTime time(int i) throws SQLException {
        if (!sqlite) return rows.getObject(i, LocalTime.class);
        String value = iso(i);
        return value == null ? null : LocalTime.parse(value);
    }

    public LocalDateTime dateTime(int i) throws SQLException {
        if (!sqlite) return rows.getObject(i, LocalDateTime.class);
        String value = iso(i);
        return value == null ? null : LocalDateTime.parse(value);
    }

    public OffsetDateTime offset(int i) throws SQLException {
        if (mysql) {
            LocalDateTime utc = rows.getObject(i, LocalDateTime.class);
            return utc == null ? null : utc.atOffset(ZoneOffset.UTC);
        }
        if (!sqlite) return rows.getObject(i, OffsetDateTime.class);
        String value = iso(i);
        if (value == null) return null;
        boolean zoned = value.endsWith("Z") || value.indexOf('+', 10) >= 0 || value.indexOf('-', 10) >= 0;
        return OffsetDateTime.parse(zoned ? value : value + "Z");
    }

    public Instant instant(int i) throws SQLException {
        OffsetDateTime value = offset(i);
        return value == null ? null : value.withOffsetSameInstant(ZoneOffset.UTC).toInstant();
    }

    public <E extends Enum<E>> E constant(int i, Class<E> type) throws SQLException {
        String value = rows.getString(i);
        if (value == null) return null;
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException e) {
            throw new DataException("the database has a " + type.getSimpleName() + " the application does not know: " + value);
        }
    }
}
