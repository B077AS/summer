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
import java.time.Duration;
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
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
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
    private final Duration patience;
    /** Whose resources may hold change files; null without the container. */
    private Class<?> application;
    /** Seconds that a statement may take, or 0 for as long as it wants. A transaction can have its own. */
    private final int limit;
    private final Map<Class<?>, Reader<?>> readers = new ConcurrentHashMap<>();
    /** The columns a type is read from, by name. */
    private final Map<Class<?>, List<String>> needed = new ConcurrentHashMap<>();
    private final Map<Class<?>, Model<?>> models = new LinkedHashMap<>();
    private final List<Checked> queries = new ArrayList<>();

    public Db(Pool pool, @Config("db.schema") @Default("check") String schema, @Config("db.schema-drop") @Default("false") boolean drop,
              @Config("db.changes") @Default("db/changes") String changes, @Config("db.pending") @Default("db/pending.sql") String pending,
              @Config("db.query.timeout") @Default("0s") Duration timeout,
              @Config("db.schema-lock-timeout") @Default("2s") Duration lockTimeout) {
        if (!Set.of("check", "apply", "off").contains(schema)) throw new IllegalArgumentException("db.schema is check, apply or off");
        if (timeout.isNegative()) throw new IllegalArgumentException("db.query.timeout is a time such as 30s, or 0s for none");
        if (lockTimeout.isNegative()) throw new IllegalArgumentException("db.schema-lock-timeout is a time such as 2s, or 0s for none");
        this.pool = pool;
        this.mode = schema;
        this.patience = lockTimeout;
        this.drop = drop;
        this.changes = Path.of(changes);
        this.pending = Path.of(pending);
        this.limit = seconds(timeout);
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

    /** JDBC counts in seconds. More than this overflows in H2's driver. */
    static int seconds(Duration timeout) { return (int) Math.min(2_000_000, timeout.plusNanos(999_999_999).toSeconds()); }

    /** For code that does not use the container. */
    public static Db of(Pool pool) { return new Db(pool, "off", false, "db/changes", "db/pending.sql", Duration.ZERO, Duration.ZERO); }

    private <T> void basic(Class<T> type, Reader<T> reader) { readers.put(type, reader); }

    /** For the generated wiring: the change files of this application's resources are run. */
    public void application(Class<?> application) { this.application = application; }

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
            if (!mode.equals("off")) new Schema(pool, List.copyOf(models.values()), models, mode.equals("apply"), drop, changes, application, pending, patience).run();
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
     * For generated code: fetches relations of rows already read, one query for each relation however many rows there are
     * (up to 500). {@code room.owner} is the owner of each room.
     * Returns the rows, which for records are new ones.
     */
    public <T> List<T> load(List<T> rows, Class<T> type, String... names) {
        if (rows.isEmpty()) return rows;
        Model<T> model = model(type);
        List<T> out = new ArrayList<>(rows);
        Map<String, List<String>> further = new LinkedHashMap<>();      // "room.owner": the owner is loaded with the rooms
        for (String name : names) {
            int dot = name.indexOf('.');
            List<String> rest = further.computeIfAbsent(dot < 0 ? name : name.substring(0, dot), x -> new ArrayList<>());
            if (dot >= 0) rest.add(name.substring(dot + 1));
        }
        further.forEach((name, rest) -> {
            int at = -1;
            for (int i = 0; i < model.relations().size(); i++) if (model.relations().get(i).name().equals(name)) at = i;
            if (at < 0) throw new DataException(model.table() + " has no relation " + name);
            relation(out, model, at, model.relations().get(at), model(model.relations().get(at).target()), rest.toArray(String[]::new));
        });
        return out;
    }

    private <T, U> void relation(List<T> rows, Model<T> model, int at, Model.Relation relation, Model<U> target, String[] further) {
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
            for (U row : load(sql.list(target.type()), target.type(), further)) {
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

        /**
         * Hands over every row as it arrives, and returns how many there were: a result of any size needs the memory of some
         * hundred rows. The connection is busy until the last one. Not on H2 inside the application, which first puts the
         * whole result together. What {@code row} asks the database meanwhile takes a second connection, unless a transaction
         * is around it all. {@code load} names relations, fetched for 500 rows at a time.
         */
        @SafeVarargs @SuppressWarnings("varargs")
        public final <T> long each(Class<T> type, Consumer<? super T> row, String... load) {
            if (load.length == 0) return stream(reader(type), row);
            if (pool.kind().equals("jdbc:mysql") && Transaction.active()) {
                throw new DataException("MySQL's driver cannot load relations in a transaction while each(...) is reading in it: read outside the transaction. In: " + text);
            }
            boolean shares = !pool.mysql();     // those can answer another question on the connection that is reading
            List<T> some = new ArrayList<>();
            Runnable hand = () -> {
                Pool.Reading reading = shares && Pool.READING.isBound() && Pool.READING.get().pool() == pool ? Pool.READING.get() : null;
                List<T> loaded = reading == null ? load(some, type, load) : ScopedValue.where(LOADING, reading).call(() -> load(some, type, load));
                loaded.forEach(row);
                some.clear();
            };
            long rows = stream(reader(type), r -> {
                some.add(r);
                if (some.size() == 500) hand.run();
            });
            if (!some.isEmpty()) hand.run();
            return rows;
        }

        private <T> long stream(Reader<T> reader, Consumer<? super T> row) {
            NamedSql given = NamedSql.of(text, bound);
            if (changesRows(given)) return Transaction.call(false, () -> stream(reader, row));      // stopped early, it changes nothing
            // SQLite would also find the rows that are inserted meanwhile, and never end: so the whole result is put aside first
            NamedSql named = pool.sqlite() && Transaction.writable() && SELECT.matcher(given.sql()).lookingAt()
                    ? new NamedSql("with summer_rows as materialized (" + trimmed(given.sql()) + "\n) select * from summer_rows", given.values(), false) : given;
            boolean theirs = pool.kind().equals("jdbc:mysql");      // that driver streams only when asked in this way
            Call<Long> call = c -> {
                boolean alone = !Transaction.active();
                boolean blocks = false;
                if (alone && pool.sqlite()) {
                    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("pragma journal_mode")) {
                        blocks = r.next() && !r.getString(1).equalsIgnoreCase("wal");
                    }
                }
                // PostgreSQL sends rows in parts only inside a transaction
                boolean own = alone && pool.kind().equals("jdbc:postgresql");
                if (own) c.setAutoCommit(false);
                boolean done = false;
                Pool.Reading outer = Pool.READING.isBound() ? Pool.READING.get() : null;
                long count;
                try (PreparedStatement s = c.prepareStatement(named.sql(), ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                    s.setFetchSize(theirs ? Integer.MIN_VALUE : 500);
                    set(s, named.values());
                    try (ResultSet rows = begun(s)) {
                        Cursor cursor = new Cursor(rows, pool.sqlite(), pool.mysql());
                        try {
                            count = ScopedValue.where(Pool.READING, new Pool.Reading(pool, c, alone, blocks, outer)).call(() -> {
                                long n = 0;
                                while (rows.next()) {
                                    row.accept(reader.read(cursor));
                                    n++;
                                }
                                return n;
                            });
                            done = true;
                        } finally {
                            // these drivers would first read all that is left, and cancel() does not stop them. In a transaction they have to
                            if (!done && alone && pool.mysql()) c.abort(Runnable::run);
                        }
                    }
                    if (own) c.commit();
                    return count;
                }
                // what is left open after a failure the pool takes back
            };
            return named.writes() ? write(text, true, call) : run(text, call);
        }

        /** One page of the query's rows, and how many there are in all. The query should have an {@code order by}. */
        public <T> Page<T> page(Class<T> type, PageRequest page) {
            String inner = trimmed(text);
            List<T> items = query(inner + "\nlimit " + page.size() + " offset " + page.offset(), reader(type), Integer.MAX_VALUE);
            if (!items.isEmpty() && items.size() < page.size()) return new Page<>(items, page.number(), page.size(), page.offset() + items.size());
            long total = query("select count(*) from (" + inner + "\n) summer_count", Db.this.<Long>reader(Long.class), 1).getFirst();
            return new Page<>(items, page.number(), page.size(), total);
        }

        /** The one row, or empty. More than one is a mistake in the query. */
        public <T> Optional<T> find(Class<T> type) {
            List<T> found = query(text, reader(type), ONE);
            return found.isEmpty() ? Optional.empty() : Optional.ofNullable(found.getFirst());
        }

        /** The one row. */
        public <T> T one(Class<T> type) {
            List<T> found = query(text, reader(type), ONE);
            if (found.isEmpty()) throw new DataException("no row for: " + text);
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
                try (PreparedStatement s = c.prepareStatement(named.sql()); var _ = limited(s)) {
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
                try (PreparedStatement s = h2 ? c.prepareStatement(named.sql(), new String[] {column}) : c.prepareStatement(named.sql());
                     var _ = limited(s)) {
                    set(s, named.values());
                    if (h2) s.executeUpdate();
                    try (ResultSet key = h2 ? s.getGeneratedKeys() : s.executeQuery()) {
                        if (!key.next()) throw new DataException("the database returned no key for: " + text);
                        long made = key.getLong(1);
                        key.next();     // SQLite commits at the end of the rows, and only here says that it could not
                        return made;
                    }
                }
            });
        }

        /** Asked for one, and a second is a mistake. */
        private static final int ONE = -1;

        private <T> List<T> query(String sql, Reader<T> reader, int most) {
            NamedSql named = NamedSql.of(sql, bound);
            if (changesRows(named)) return Transaction.call(false, () -> query(sql, reader, most));
            Call<List<T>> call = c -> {
                try (PreparedStatement s = c.prepareStatement(named.sql()); var _ = limited(s)) {
                    set(s, named.values());
                    if (named.writes() && !s.execute()) throw new DataException("it returns no rows: use update(), or add returning. In: " + sql);
                    try (ResultSet rows = named.writes() ? s.getResultSet() : s.executeQuery()) {
                        Cursor cursor = new Cursor(rows, pool.sqlite(), pool.mysql());
                        List<T> out = new ArrayList<>();
                        while ((most == ONE || out.size() < most) && rows.next()) {
                            if (most == ONE && !out.isEmpty()) throw new DataException("more than one row for: " + sql);
                            out.add(reader.read(cursor));
                        }
                        return out;
                    }
                }
            };
            return named.writes() ? write(sql, true, call) : run(sql, call);       // insert ... returning
        }
    }

    private static final int BATCH = 500;
    /** Of a statement with many rows in it: servers refuse one that is too large, MySQL 5.7 from 4 MB. */
    private static final long BYTES = 2_000_000;
    private static final java.util.regex.Pattern SELECT = java.util.regex.Pattern.compile("(?is)(?:[\\s(]+|--[^\n]*|/\\*.*?\\*/)*+(select|with|values)\\b");
    private static final java.util.regex.Pattern TABLES = java.util.regex.Pattern.compile("(?i)[\\s(]*(truncate|create|alter|drop)\\b");
    /** The connection that is reading, for the relations of what it read. */
    private static final ScopedValue<Pool.Reading> LOADING = ScopedValue.newInstance();

    /** {@code insert ... returning} and the like, outside a transaction: if its rows cannot be read, nothing should have changed. */
    private static boolean changesRows(NamedSql named) {
        return named.writes() && !Transaction.active() && !TABLES.matcher(named.sql()).lookingAt();
    }

    private static String trimmed(String sql) {
        String out = sql.strip();
        while (out.endsWith(";")) out = out.substring(0, out.length() - 1).strip();
        return out;
    }

    private static long size(Object value) {
        return value instanceof String s ? 3L * s.length() : value instanceof Model.JsonText j ? 3L * j.text().length() : value instanceof byte[] b ? b.length : 16;
    }

    /** Which of these keys are in the table. The database compares them: it may hold "IT" to be "it". */
    java.util.BitSet present(String table, List<String> names, List<Object[]> keys) {
        java.util.BitSet out = new java.util.BitSet(keys.size());
        for (int from = 0; from < keys.size(); from += 100) {
            int to = Math.min(keys.size(), from + 100);
            StringBuilder text = new StringBuilder();
            for (int i = from; i < to; i++) {
                text.append(i == from ? "" : " union all ").append("select ").append(i - from).append(" as n from \"").append(table).append("\" where ");
                for (int k = 0; k < names.size(); k++) text.append(k == 0 ? "" : " and ").append('"').append(names.get(k)).append("\" = :k").append(i - from).append('_').append(k);
            }
            Sql sql = sql(text.toString());
            for (int i = from; i < to; i++) for (int k = 0; k < names.size(); k++) sql.bind("k" + (i - from) + "_" + k, keys.get(i)[k]);
            for (int i : sql.list(row -> row.integer(1))) out.set(from + i);
        }
        return out;
    }

    /** One statement for many rows of values, sent together. Says how many rows each changed. */
    int[] updateAll(String text, List<Map<String, Object>> rows) {
        int[] out = new int[rows.size()];
        inBatches(text, rows, null, (s, from, count) -> System.arraycopy(s.executeBatch(), 0, out, from, count));
        return out;
    }

    /** As {@link #updateAll}, for inserts. Returns the key that each row was given, or null if no {@code key} column is named. */
    long[] insertAll(String text, List<Map<String, Object>> rows, String key) {
        if (key == null) {
            inBatches(text, rows, null, (s, from, count) -> s.executeBatch());
            return null;
        }
        long[] out = new long[rows.size()];
        if (pool.sqlite()) {        // no server to go to, and its driver gives only the last key of a batch
            String returning = text + " returning \"" + key + "\"";
            write(text, true, c -> {
                try (PreparedStatement s = c.prepareStatement(NamedSql.of(returning, rows.getFirst()).sql())) {
                    for (int i = 0; i < out.length; i++) {
                        set(s, NamedSql.of(returning, rows.get(i)).values());
                        try (var _ = limited(s); ResultSet made = s.executeQuery()) {
                            made.next();
                            out[i] = made.getLong(1);
                            made.next();
                        }
                    }
                }
                return null;
            });
            return out;
        }
        inBatches(text, rows, key, (s, from, count) -> {
            s.executeBatch();
            keys(s, out, from, count, text);
        });
        return out;
    }

    private static void keys(PreparedStatement s, long[] out, int from, int count, String text) throws SQLException {
        try (ResultSet made = s.getGeneratedKeys()) {
            int i = 0;
            while (i < count && made.next()) out[from + i++] = made.getLong(1);
            if (i < count) throw new DataException("the database returned " + i + " keys for " + count + " rows of: " + text);
        }
    }

    /**
     * Many rows in one insert, for MySQL's driver: it sends a batch one by one. {@code text} ends before {@code values}.
     */
    long[] insertTogether(String text, List<String> names, List<Map<String, Object>> rows, String key) {
        long[] out = new long[rows.size()];
        int most = Math.max(1, Math.min(BATCH, 60_000 / names.size()));     // 65535 parameters is the limit
        write(text, true, c -> {
            int count;
            for (int from = 0; from < rows.size(); from += count) {
                long bytes = 0;
                for (count = 0; count < most && from + count < rows.size(); count++) {
                    for (Object value : rows.get(from + count).values()) bytes += size(value);
                    if (bytes > BYTES && count > 0) break;
                }
                String one = "(" + String.join(", ", java.util.Collections.nCopies(names.size(), "?")) + ")";
                String sql = text + " values " + String.join(", ", java.util.Collections.nCopies(count, one));
                try (PreparedStatement s = key == null ? c.prepareStatement(sql) : c.prepareStatement(sql, new String[] {key});
                     var _ = limited(s)) {
                    List<Object> values = new ArrayList<>(count * names.size());
                    for (int i = 0; i < count; i++) for (String name : names) values.add(rows.get(from + i).get(name));
                    set(s, values);
                    s.executeUpdate();
                    if (key != null) keys(s, out, from, count, text);
                }
            }
            return null;
        });
        return out;
    }

    private interface Sending {
        void send(PreparedStatement s, int from, int count) throws SQLException;
    }

    private void inBatches(String text, List<Map<String, Object>> rows, String key, Sending sending) {
        write(text, true, c -> {
            String sql = NamedSql.of(text, rows.getFirst()).sql();
            try (PreparedStatement s = key == null ? c.prepareStatement(sql) : c.prepareStatement(sql, new String[] {key})) {
                for (int from = 0; from < rows.size(); from += BATCH) {
                    int count = Math.min(BATCH, rows.size() - from);
                    for (int i = from; i < from + count; i++) {
                        set(s, NamedSql.of(text, rows.get(i)).values());
                        s.addBatch();
                    }
                    try (var _ = limited(s)) {
                        sending.send(s, from, count);
                    }
                }
            }
            return null;
        });
    }

    private interface Limited extends AutoCloseable {
        @Override void close() throws SQLException;
    }

    /** Stops a statement of SQLite's, whose driver takes a query timeout only for the wait for a lock. */
    private static final class Alarm implements Limited {
        /** Not a virtual thread: SQLite's queries hold on to the threads that those run on. */
        private static final ScheduledThreadPoolExecutor CLOCK = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("summer-query-timeout").factory());
        static { CLOCK.setRemoveOnCancelPolicy(true); }

        private final Statement statement;
        private final Future<?> ring;
        private boolean over;

        Alarm(Statement statement, int seconds) {
            this.statement = statement;
            this.ring = CLOCK.schedule(this::ring, seconds, TimeUnit.SECONDS);
        }

        private synchronized void ring() {
            if (over) return;
            try {
                statement.cancel();
            } catch (SQLException e) {
                System.getLogger(Db.class.getName()).log(System.Logger.Level.WARNING, "a query past db.query.timeout could not be stopped", e);
            }
        }

        /** After this it stops nothing: the connection's next statement is someone else's. */
        @Override public synchronized void close() {
            over = true;
            ring.cancel(false);
        }
    }

    private int limit() {
        Integer own = Transaction.limit();
        return own == null ? limit : own;
    }

    /** Holds a statement to its time limit until this is closed. Null if there is none. */
    private Limited limited(Statement s) throws SQLException {
        int limit = limit();
        if (limit == 0) return null;
        if (pool.sqlite()) return new Alarm(s, limit);
        // put back at once: H2 has one for the whole connection, and MySQL's driver keeps it on a statement that it hands out again
        int before = s.getQueryTimeout();
        s.setQueryTimeout(limit);
        return () -> s.setQueryTimeout(before);
    }

    /** For rows read one by one: what the reader does with them is not the query's time. */
    private ResultSet begun(PreparedStatement s) throws SQLException {
        try (var _ = limited(s)) {
            return s.executeQuery();
        }
    }

    /**
     * What runs in {@code work} takes its connections from the pool of {@code db.pools.<name>}, on this thread. It begins no transaction;
     * those inside may be several: {@code db.on("documents", () -> { prepare(); send(); finish(); })}.
     */
    public void on(String pool, Transaction.Work work) {
        on(pool, () -> {
            work.run();
            return null;
        });
    }

    /** The same for work that returns a value. */
    public <T> T on(String pool, Callable<T> work) {
        this.pool.known(pool);
        try {
            return ScopedValue.where(Pool.NAME, pool).<T, Exception>call(work::call);
        } catch (Exception e) {
            throw Transaction.<RuntimeException>unchecked(e);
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

    static void notWhileReading(Pool pool, Connection joined, String sql) {
        if (pool.kind().equals("jdbc:mysql") && Pool.Reading.any(r -> !r.alone() && r.connection() == joined)) {
            throw new DataException("MySQL's driver takes no other statement in a transaction while each(...) is reading in it: "
                    + "read outside the transaction, or collect the rows first. In: " + sql);
        }
    }

    private <T> T run(String sql, Call<T> call) {
        tables();
        try {
            if (LOADING.isBound() && LOADING.get().pool() == pool) return call.with(LOADING.get().connection());
            Connection joined = Transaction.connection(pool);
            if (joined != null) {
                notWhileReading(pool, joined, sql);
                return call.with(joined);
            }
            try (Connection own = pool.getConnection()) {
                return call.with(own);
            }
        } catch (SQLException e) {
            Transaction.failed(pool, DataException.behind(e));
            int limit = limit();
            if (limit > 0 && DataException.stopped(e)) {
                // it may have rolled back by itself, and what came next would be kept on its own
                if (pool.sqlite()) Transaction.ended();
                throw DataException.stopped(sql, (Transaction.limit() == null ? "db.query.timeout" : "@Tx(timeout)") + " is " + limit + " s", e);
            }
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

    /** Whether a batch is sent one by one: see {@link #insertTogether}. */
    boolean batchesOneByOne() { return pool.kind().equals("jdbc:mysql"); }

    private void set(PreparedStatement s, List<Object> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            if (values.get(i) instanceof Null none) setNull(s, i + 1, none.type());
            else if (values.get(i) instanceof Model.JsonText json && pool.kind().equals("jdbc:postgresql")) s.setObject(i + 1, json.text(), java.sql.Types.OTHER);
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
        if (d.precision() <= 15) {
            double near = d.doubleValue();
            if (Double.isInfinite(near)) throw new DataException("SQLite cannot keep a number this large");
            return near;
        }
        throw new DataException("SQLite keeps 15 digits of a number with a fraction, and this one has " + d.precision()
                + ": round it, or keep it as text");
    }

    /** What the driver is given. */
    private Object stored(Object value) {
        Object v = value instanceof Optional<?> o ? o.orElse(null) : value;
        if (v instanceof Enum<?> e) return e.name();
        if (v instanceof Model.JsonText json) return json.text();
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
