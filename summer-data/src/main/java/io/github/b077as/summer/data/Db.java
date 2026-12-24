package io.github.b077as.summer.data;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Page;
import io.github.b077as.summer.core.PageRequest;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * SQL with named parameters. {@code db.sql("select * from users where name like :name").bind("name", "a%").list(User.class)}.
 * Values are always bound, never put into the text. Inside a {@link Transaction} every call uses its connection; outside,
 * each takes one and gives it back.
 */
@Component
public class Db {
    /** Reads one row. */
    @FunctionalInterface
    public interface Reader<T> {
        T read(Cursor row) throws SQLException;
    }

    private record Checked(String where, String sql, String[] names, Class<?>[] types, Class<?> row) { }

    /** A null that knows what it would have been: PostgreSQL cannot plan {@code :x is null} without that. */
    private record Null(Class<?> type) { }

    private final Pool pool;
    private final String mode;
    private final boolean drop;
    private final Path changes;
    private final Path pending;
    private final Map<Class<?>, Reader<?>> readers = new ConcurrentHashMap<>();
    /** The columns a type is read from, by name. */
    private final Map<Class<?>, List<String>> needed = new ConcurrentHashMap<>();
    private final Map<Class<?>, Model<?>> models = new LinkedHashMap<>();
    private final List<Checked> queries = new ArrayList<>();

    public Db(Pool pool, @Config("db.schema") @Default("check") String schema, @Config("db.schema-drop") @Default("false") boolean drop,
              @Config("db.changes") @Default("db/changes") String changes, @Config("db.pending") @Default("db/pending.sql") String pending) {
        if (!Set.of("check", "apply", "off").contains(schema)) throw new IllegalArgumentException("db.schema is check, apply or off");
        this.pool = pool;
        this.mode = schema;
        this.drop = drop;
        this.changes = Path.of(changes);
        this.pending = Path.of(pending);
        basic(String.class, r -> r.text(1));
        basic(Integer.class, r -> r.integer(1));
        basic(Long.class, r -> r.whole(1));
        basic(Double.class, r -> r.number(1));
        basic(Boolean.class, r -> r.bool(1));
        basic(BigDecimal.class, r -> r.decimal(1));
        basic(UUID.class, r -> r.uuid(1));
        basic(Instant.class, r -> r.instant(1));
        basic(LocalDate.class, r -> r.date(1));
        basic(LocalTime.class, r -> r.time(1));
        basic(LocalDateTime.class, r -> r.dateTime(1));
        basic(OffsetDateTime.class, r -> r.offset(1));
    }

    /** For code that does not use the container. */
    public static Db of(Pool pool) { return new Db(pool, "off", false, "db/changes", "db/pending.sql"); }

    private <T> void basic(Class<T> type, Reader<T> reader) { readers.put(type, reader); }

    /** For the generated wiring: how a record is read, and from which columns. */
    public <T> void register(Class<T> type, Reader<T> reader, String... columns) {
        readers.put(type, reader);
        needed.put(type, List.of(columns));
    }

    /** For the generated wiring: a table. */
    public <T> void register(Model<T> model) {
        models.put(model.type(), model);
        readers.put(model.type(), model.reader());
        needed.put(model.type(), model.fields().stream().map(Model.Field::name).toList());
    }

    /** For the generated wiring: a repository's query, to be tried against the database at startup. {@code row} is what it returns, if rows. */
    public void check(String where, String sql, String[] names, Class<?>[] types, Class<?> row) { queries.add(new Checked(where, sql, names, types, row)); }

    private volatile boolean tablesReady;

    /** At the start, or before the first statement if a component's constructor already runs one. */
    private void tables() {
        if (tablesReady) return;
        synchronized (this) {
            if (tablesReady) return;
            if (!mode.equals("off")) new Schema(pool, List.copyOf(models.values()), models, mode.equals("apply"), drop, changes, pending).run();
            tablesReady = true;
        }
    }

    /** For the generated wiring, once everything is registered: brings the schema up to date and tries every query. */
    public void ready() {
        tables();
        for (Checked q : queries) {
            Map<String, Object> bound = new LinkedHashMap<>();
            for (int i = 0; i < q.names().length; i++) bound.put(q.names()[i], q.types()[i] == null ? null : new Null(q.types()[i]));
            NamedSql named = NamedSql.of(q.sql(), bound);
            try (Connection c = pool.getConnection()) {
                if (pool.mysql()) prepareThere(c, named.sql());
                try (PreparedStatement s = c.prepareStatement(named.sql())) {
                    set(s, named.values());
                    s.getParameterMetaData();           // PostgreSQL only looks at a statement when asked about it
                    ResultSetMetaData meta = q.row() == null ? null : s.getMetaData();
                    if (meta == null || meta.getColumnCount() == 0) continue;
                    Map<String, Integer> columns = Cursor.columns(meta);
                    for (String column : needed.getOrDefault(q.row(), List.of())) Cursor.column(columns, column);
                }
            } catch (SQLException e) {
                throw DataException.of(q.where() + ": " + q.sql(), e);
            } catch (DataException e) {
                throw new DataException(q.where() + ": " + e.getMessage() + " in: " + q.sql());
            }
        }
    }

    /** MySQL's and MariaDB's drivers say nothing about a statement the server refuses to prepare, until it runs. */
    private static void prepareThere(Connection c, String sql) throws SQLException {
        try (PreparedStatement text = c.prepareStatement("set @summer_check = ?"); Statement s = c.createStatement()) {
            text.setString(1, sql);
            text.execute();
            try {
                s.execute("prepare summer_check from @summer_check");
                s.execute("deallocate prepare summer_check");
            } catch (SQLException e) {
                if (e.getErrorCode() != 1295) throw e;      // a command that cannot be prepared, and may still be right
            } finally {
                s.execute("set @summer_check = null");
            }
        }
    }

    @SuppressWarnings("unchecked")
    <T> Model<T> model(Class<T> type) {
        Model<?> model = models.get(type);
        if (model == null) throw new DataException(type.getName() + " is not a registered @Table");
        return (Model<T>) model;
    }

    public Sql sql(String text) { return new Sql(text); }

    private static Object plain(Object value) {
        Object v = value instanceof Optional<?> o ? o.orElse(null) : value;
        return v instanceof Integer || v instanceof Short || v instanceof Byte ? ((Number) v).longValue() : v;
    }

    /**
     * For generated code: fetches relations of rows already read, one query for each relation however many rows there are.
     * Returns the rows, which for records are new ones.
     */
    public <T> List<T> load(List<T> rows, Class<T> type, String... names) {
        if (rows.isEmpty()) return rows;
        Model<T> model = model(type);
        List<T> out = new ArrayList<>(rows);
        for (String name : names) {
            int at = -1;
            for (int i = 0; i < model.relations().size(); i++) if (model.relations().get(i).name().equals(name)) at = i;
            if (at < 0) throw new DataException(model.table() + " has no relation " + name);
            relation(out, model, at, model.relations().get(at), model(model.relations().get(at).target()));
        }
        return out;
    }

    private <T, U> void relation(List<T> rows, Model<T> model, int at, Model.Relation relation, Model<U> target) {
        List<Integer> mine = relation.many() ? model.keys() : relation.columns().stream().map(model::column).toList();
        List<Integer> theirs = relation.many() ? relation.columns().stream().map(target::column).toList() : target.keys();
        Set<List<Object>> wanted = new LinkedHashSet<>();
        List<List<Object>> keys = new ArrayList<>(rows.size());
        for (T row : rows) {
            Object[] values = model.values().apply(row);
            List<Object> key = Arrays.asList(mine.stream().map(i -> plain(values[i])).toArray());
            keys.add(key);
            if (!key.contains(null)) wanted.add(key);
        }
        Map<List<Object>, List<U>> found = new HashMap<>();
        List<List<Object>> all = List.copyOf(wanted);
        for (int from = 0; from < all.size(); from += 500) {
            List<List<Object>> batch = all.subList(from, Math.min(all.size(), from + 500));
            StringBuilder where = new StringBuilder();
            for (int k = 0; k < batch.size(); k++) {
                where.append(k == 0 ? "(" : " or (");
                for (int c = 0; c < theirs.size(); c++) {
                    where.append(c == 0 ? "" : " and ").append('"').append(target.fields().get(theirs.get(c)).name()).append("\" = :k").append(k).append('_').append(c);
                }
                where.append(')');
            }
            String order = relation.many() ? target.keys().stream().map(k -> '"' + target.fields().get(k).name() + '"').collect(Collectors.joining(", ", " order by ", "")) : "";
            Sql sql = sql("select " + target.columns() + " from \"" + target.table() + "\" where " + where + order);
            for (int k = 0; k < batch.size(); k++) for (int c = 0; c < theirs.size(); c++) sql.bind("k" + k + "_" + c, batch.get(k).get(c));
            for (U row : sql.list(target.type())) {
                Object[] values = target.values().apply(row);
                found.computeIfAbsent(Arrays.asList(theirs.stream().map(i -> plain(values[i])).toArray()), x -> new ArrayList<>()).add(row);
            }
        }
        for (int i = 0; i < rows.size(); i++) {
            List<U> match = found.getOrDefault(keys.get(i), List.of());
            Object value = relation.many() ? Many.of(match) : One.of(match.isEmpty() ? null : match.getFirst());
            rows.set(i, model.attach().apply(rows.get(i), at, value));
        }
    }

    /** One statement being put together. Not for sharing between threads. */
    public final class Sql {
        private final String text;
        private final Map<String, Object> bound = new LinkedHashMap<>();

        private Sql(String text) { this.text = text; }

        /** A collection becomes as many parameters as it has elements, for {@code in (:ids)}. */
        public Sql bind(String name, Object value) {
            bound.put(name, value);
            return this;
        }

        /** As {@link #bind(String, Object)}, saying what type a null has: {@code :x is null or name = :x} needs it. */
        public Sql bind(String name, Object value, Class<?> type) {
            Object v = value instanceof Optional<?> o ? o.orElse(null) : value;
            bound.put(name, v == null ? new Null(type) : v);
            return this;
        }

        /** Every row. A single column can be read as {@code String}, {@code Long} and the like. */
        public <T> List<T> list(Class<T> type) { return query(text, reader(type), Integer.MAX_VALUE); }

        public <T> List<T> list(Reader<T> reader) { return query(text, reader, Integer.MAX_VALUE); }

        /** One page of the query's rows, and how many there are in all. The query should have an {@code order by}. */
        public <T> Page<T> page(Class<T> type, PageRequest page) {
            String inner = text.strip();
            while (inner.endsWith(";")) inner = inner.substring(0, inner.length() - 1);
            List<T> items = query(inner + "\nlimit " + page.size() + " offset " + page.offset(), reader(type), Integer.MAX_VALUE);
            if (!items.isEmpty() && items.size() < page.size()) return new Page<>(items, page.number(), page.size(), page.offset() + items.size());
            long total = query("select count(*) from (" + inner + "\n) summer_count", Db.this.<Long>reader(Long.class), 1).getFirst();
            return new Page<>(items, page.number(), page.size(), total);
        }

        /** The one row, or empty. More than one is a mistake in the query. */
        public <T> Optional<T> find(Class<T> type) {
            List<T> found = query(text, reader(type), 2);
            if (found.size() > 1) throw new DataException("more than one row for: " + text);
            return found.isEmpty() ? Optional.empty() : Optional.ofNullable(found.getFirst());
        }

        /** The one row. */
        public <T> T one(Class<T> type) {
            List<T> found = query(text, reader(type), 2);
            if (found.isEmpty()) throw new DataException("no row for: " + text);
            if (found.size() > 1) throw new DataException("more than one row for: " + text);
            if (found.getFirst() == null) throw new DataException("the value is null: ask for an Optional, in: " + text);
            return found.getFirst();
        }

        /**
         * Runs any statement for its effect, and says how many rows it changed: insert, update, delete, truncate, create, vacuum
         * and the like. Rows that it returns are left unread. What can be undone, and what a database counts for a
         * statement that is not an insert, update or delete, differs between databases.
         */
        public int update() {
            NamedSql named = NamedSql.of(text, bound);
            return write(text, named.writes(), c -> {
                try (PreparedStatement s = c.prepareStatement(named.sql())) {
                    set(s, named.values());
                    return s.execute() ? 0 : Math.max(0, s.getUpdateCount());
                }
            });
        }

        long insertReturningKey(String column) {
            // H2 and MySQL have no "returning"
            boolean h2 = pool.kind().equals("jdbc:h2") || pool.mysql();
            NamedSql named = NamedSql.of(h2 ? text : text + " returning \"" + column + "\"", bound);
            return write(text, true, c -> {
                try (PreparedStatement s = h2 ? c.prepareStatement(named.sql(), new String[] {column}) : c.prepareStatement(named.sql())) {
                    set(s, named.values());
                    if (h2) s.executeUpdate();
                    try (ResultSet key = h2 ? s.getGeneratedKeys() : s.executeQuery()) {
                        if (!key.next()) throw new DataException("the database returned no key for: " + text);
                        return key.getLong(1);
                    }
                }
            });
        }

        private <T> List<T> query(String sql, Reader<T> reader, int most) {
            NamedSql named = NamedSql.of(sql, bound);
            Call<List<T>> call = c -> {
                try (PreparedStatement s = c.prepareStatement(named.sql())) {
                    set(s, named.values());
                    try (ResultSet rows = s.executeQuery()) {
                        Cursor cursor = new Cursor(rows, pool.sqlite(), pool.mysql());
                        List<T> out = new ArrayList<>();
                        while (out.size() < most && rows.next()) out.add(reader.read(cursor));
                        return out;
                    }
                }
            };
            return named.writes() ? write(sql, true, call) : run(sql, call);       // insert ... returning
        }
    }

    private interface Call<T> {
        T with(Connection c) throws SQLException;
    }

    /** @param surely it changes data, which a read-only transaction refuses */
    private <T> T write(String sql, boolean surely, Call<T> call) {
        Transaction.writing(pool, sql, surely);
        if (!pool.sqlite() || Transaction.active()) return run(sql, call);
        try {
            pool.lockWriter();
        } catch (SQLException e) {
            throw DataException.of(sql, e);
        }
        try {
            return run(sql, call);
        } finally {
            pool.unlockWriter();
        }
    }

    private <T> T run(String sql, Call<T> call) {
        tables();
        try {
            Connection joined = Transaction.connection(pool);
            if (joined != null) return call.with(joined);
            try (Connection own = pool.getConnection()) {
                return call.with(own);
            }
        } catch (SQLException e) {
            throw DataException.of(sql, e);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> Reader<T> reader(Class<T> type) {
        Reader<?> reader = readers.get(type);
        if (reader == null) throw new DataException("cannot read rows into " + type.getName() + ": put @Row on the record");
        return (Reader<T>) reader;
    }

    boolean mysql() { return pool.mysql(); }

    boolean sqlite() { return pool.sqlite(); }

    private void set(PreparedStatement s, List<Object> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            if (values.get(i) instanceof Null none) setNull(s, i + 1, none.type());
            else s.setObject(i + 1, stored(values.get(i)));
        }
    }

    private void setNull(PreparedStatement s, int at, Class<?> type) throws SQLException {
        String name = !pool.kind().equals("jdbc:postgresql") ? null
                : type == String.class || type.isEnum() ? "text"
                : type == Long.class ? "int8"
                : type == Integer.class || type == Short.class ? "int4"
                : type == Boolean.class ? "bool"
                : type == Double.class || type == Float.class ? "float8"
                : type == BigDecimal.class ? "numeric"
                : type == UUID.class ? "uuid"
                : type == LocalDate.class ? "date"
                : type == LocalTime.class ? "time"
                : type == LocalDateTime.class ? "timestamp"
                : type == Instant.class || type == OffsetDateTime.class ? "timestamptz" : null;
        if (name == null) s.setObject(at, null);
        else s.setNull(at, java.sql.Types.OTHER, name);
    }

    /** As text it would be larger than every number, and SQLite rounds what has more digits than a double without a word. */
    private static Number number(BigDecimal value) {
        BigDecimal d = value.stripTrailingZeros();
        if (d.scale() <= 0 && d.precision() - d.scale() <= 18) return d.longValueExact();
        if (d.precision() <= 15) return d.doubleValue();
        throw new DataException("SQLite keeps 15 digits of a number with a fraction, and this one has " + d.precision()
                + ": round it, or keep it as text");
    }

    /** What the driver is given. */
    private Object stored(Object value) {
        Object v = value instanceof Optional<?> o ? o.orElse(null) : value;
        if (v instanceof Enum<?> e) return e.name();
        if (v instanceof Instant i) v = i.atOffset(ZoneOffset.UTC);
        if (pool.mysql()) {
            // their datetime has no zone: a moment is kept as UTC
            if (v instanceof OffsetDateTime o) return o.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
            if (v instanceof UUID) return v.toString();
        }
        if (pool.sqlite()) {
            // one fixed form for each, so that comparing and sorting the text works
            if (v instanceof OffsetDateTime o) return SqliteTime.instant(o);
            if (v instanceof LocalDateTime d) return SqliteTime.LOCAL.format(d);
            if (v instanceof LocalTime t) return SqliteTime.TIME.format(t);
            if (v instanceof UUID || v instanceof LocalDate) return v.toString();
            if (v instanceof BigDecimal d) return number(d);
        }
        return v;
    }
}
