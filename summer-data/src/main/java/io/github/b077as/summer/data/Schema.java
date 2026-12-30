package io.github.b077as.summer.data;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Brings the database to what the entities say. What was applied last is kept in {@code summer_schema}, so that only what
 * Summer made is ever changed or removed, and nothing is removed unless asked. Statements run in three groups: additions
 * and alterations, then the application's change files, then indexes and removals.
 */
final class Schema {
    private static final System.Logger LOG = System.getLogger(Schema.class.getName());

    private record Column(String name, String type, boolean notNull, String otherwise, List<String> constants, boolean removed) { }

    private record Index(String name, boolean unique, List<String> columns) { }

    private record Key(String name, List<String> columns, String table, List<String> targets, OnDelete onDelete) { }

    private static final class Table {
        String name;
        boolean owned;
        boolean removed;
        final Map<String, Column> columns = new LinkedHashMap<>();
        final List<String> primary = new ArrayList<>();
        final Map<String, Index> indexes = new LinkedHashMap<>();
        final Map<String, Key> keys = new LinkedHashMap<>();
        /** A single generated whole-number key: the database counts it. */
        boolean identity;
        /** Columns whose check for the constants is missing or has the name from before a rename. */
        final Set<String> unchecked = new LinkedHashSet<>();

        void renameColumn(String from, String to) {
            Column c = columns.remove(from);
            if (c == null) return;
            columns.put(to, new Column(to, c.type(), c.notNull(), c.otherwise(), c.constants(), c.removed()));
            primary.replaceAll(k -> k.equals(from) ? to : k);
            unchecked.remove(from);
            if (!c.constants().isEmpty()) unchecked.add(to);
        }
    }

    /** A statement, and what the record then says of its table: H2, MySQL and MariaDB cannot take back the ones that ran before one that fails. */
    private record Step(String sql, boolean early, Consumer<Map<String, Table>> effect) { }

    private static Step on(String table, String sql, Consumer<Table> effect) {
        return new Step(sql, false, all -> {
            if (all.get(table) != null) effect.accept(all.get(table));      // null: the table was there before Summer
        });
    }

    private static Step on(String table, String sql) { return on(table, sql, t -> { }); }

    private static Consumer<Table> column(String name, UnaryOperator<Column> change) {
        return t -> t.columns.computeIfPresent(name, (x, c) -> change.apply(c));
    }

    private final Pool pool;
    private final List<Model<?>> models;
    private final Map<Class<?>, Model<?>> byType;
    private final boolean apply;
    private final boolean drop;
    private final Path changeFiles;
    private final Class<?> application;
    private Map<String, String> files;
    private final Path pending;
    private final boolean sqlite;
    private final boolean postgres;
    private final boolean mysql;
    private final boolean h2;
    /** Known once connected: MariaDB and MySQL differ in a few words, whichever driver is used. */
    private boolean mariadb;

    private static final String MYSQL_LOCK = "concat('summer_', left(database(), 50))";
    /** How often a start tries again when something else holds a lock. */
    private static final int ATTEMPTS = 10;

    private final List<Step> first = new ArrayList<>();
    private ChangeFiles changes;
    private final List<Step> last = new ArrayList<>();
    private final List<String> refused = new ArrayList<>();
    private final List<String> kept = new ArrayList<>();
    private boolean rebuilt;
    /** PostgreSQL: indexes on tables that have rows, built once the rest is committed, while the application writes on. */
    private final List<Build> builds = new ArrayList<>();
    /** PostgreSQL: something of this start is committed already. */
    private boolean partly;
    /** How long a statement waits for a lock that something else holds. Zero: as long as the database has it. */
    private final Duration patience;

    private record Build(String table, Index index) { }
    /** What the record says as the statements run. */
    private Map<String, Table> state;

    Schema(Pool pool, List<Model<?>> models, Map<Class<?>, Model<?>> byType, boolean apply, boolean drop, Path changeFiles, Class<?> application, Path pending, Duration patience) {
        this.pool = pool;
        this.models = models;
        this.byType = byType;
        this.apply = apply;
        this.drop = drop;
        this.changeFiles = changeFiles;
        this.application = application;
        this.pending = pending;
        this.patience = patience;
        this.sqlite = pool.sqlite();
        this.postgres = pool.kind().equals("jdbc:postgresql");
        this.mysql = pool.mysql();
        this.h2 = pool.kind().equals("jdbc:h2");
    }

    private String options() {
        // compared byte by byte, as the others compare: "Ann" and "ann" are two names
        return mysql ? " engine=InnoDB default charset=utf8mb4 collate=" + (mariadb ? "utf8mb4_nopad_bin" : "utf8mb4_0900_bin") : "";
    }

    private String dropKey(String table, String key) {
        return "alter table " + q(table) + (mysql ? " drop foreign key " : " drop constraint if exists ") + q(key);
    }

    /** The checks on a column's constants that the database has, by the names they really have: a rename leaves the old one. */
    private List<String> checks(Connection c, String table, Column had) throws SQLException {
        String sql = postgres ? "select conname, pg_get_constraintdef(oid) from pg_constraint where contype = 'c' and conrelid = to_regclass(?)"
                : mariadb ? "select constraint_name, check_clause from information_schema.check_constraints where constraint_schema = database() and table_name = ?"
                : "select c.constraint_name, c.check_clause from information_schema.check_constraints c join information_schema.table_constraints t "
                + "on t.constraint_schema = c.constraint_schema and t.constraint_name = c.constraint_name where t.table_schema = "
                + (mysql ? "database()" : "current_schema") + " and t.table_name = ?";
        List<String> out = new ArrayList<>();
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.setString(1, postgres ? q(table) : table);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    String clause = r.getString(2);
                    if (r.getString(1).startsWith("ck_") && mentions(clause, had.name()) && had.constants().stream().allMatch(x -> mentions(clause, x))) out.add(r.getString(1));
                }
            }
        }
        return out;
    }

    private static boolean mentions(String text, String word) { return Pattern.compile("(?i)\\b" + Pattern.quote(word) + "\\b").matcher(text).find(); }

    private void dropChecks(Connection c, Table t, Column had, List<Step> to) throws SQLException {
        for (String name : checks(c, currentName(t.name), had)) {
            to.add(on(t.name, "alter table " + q(t.name) + " drop constraint " + q(name), x -> x.unchecked.add(had.name())));
        }
    }

    private Step addCheck(Table t, Column want) {
        return on(t.name, "alter table " + q(t.name) + " add " + check(t.name, want), x -> {
            column(want.name(), c -> new Column(c.name(), c.type(), c.notNull(), c.otherwise(), want.constants(), c.removed())).accept(x);
            x.unchecked.remove(want.name());
        });
    }

    private Step addIndex(Table t, Index i) { return on(t.name, createIndex(t.name, i), x -> x.indexes.put(i.name(), i)); }

    private Step addKey(Table t, Key k) { return on(t.name, "alter table " + q(t.name) + " add " + foreign(k), x -> x.keys.put(k.name(), k)); }

    private static String raw(String kind, String table, List<String> columns) { return kind + "_" + table + "_" + String.join("_", columns); }

    private static String shortened(String kind, String table, List<String> columns) {
        CRC32 sum = new CRC32();
        sum.update((kind + " " + table + " " + String.join(" ", columns)).getBytes(StandardCharsets.UTF_8));
        String raw = raw(kind, table, columns);
        return raw.substring(0, Math.min(raw.length(), 50)) + "_" + String.format("%08x", sum.getValue());
    }

    /**
     * The name of an index or constraint. PostgreSQL cuts what is too long, and two that begin alike would become one; and
     * column {@code b_c} of table {@code a} gives the same name as {@code c} of {@code a_b}. "if not exists" would then leave
     * one of the two out, a unique one included, without a word.
     */
    private String named(String kind, String table, List<String> columns) {
        String raw = raw(kind, table, columns);
        return raw.length() > (mysql ? 64 : 63) || clashing.contains(kind + " " + table + " " + String.join(" ", columns))
                ? shortened(kind, table, columns) : raw;
    }

    /** What would share its name with something of another table. One that is there already under that name keeps it. */
    private final Set<String> clashing = new HashSet<>();

    private void clashes(Map<String, Table> known) {
        Map<String, Map<String, Boolean>> all = new LinkedHashMap<>();       // name, to whose it is and whether it is there
        for (Model<?> m : models) {
            Table old = known.get(m.table());
            if (!mysql) {       // there each table has its own names for indexes
                for (Model.IndexOn i : m.indexes()) {
                    String kind = i.unique() ? "uq" : "ix";
                    String raw = raw(kind, m.table(), i.columns());
                    all.computeIfAbsent(raw, x -> new LinkedHashMap<>()).put(kind + " " + m.table() + " " + String.join(" ", i.columns()),
                            old != null && old.indexes.containsKey(raw));
                }
            }
            for (Model.Relation r : m.relations()) {
                String holder = r.many() ? byType.get(r.target()) == null ? "" : byType.get(r.target()).table() : m.table();
                String raw = raw("fk", holder, r.columns());
                Table there = known.get(holder);
                all.computeIfAbsent(raw, x -> new LinkedHashMap<>()).put("fk " + holder + " " + String.join(" ", r.columns()),
                        there != null && there.keys.containsKey(raw));
            }
        }
        for (Map<String, Boolean> same : all.values()) {
            if (same.size() < 2) continue;
            boolean one = same.values().stream().filter(there -> there).count() == 1;
            same.forEach((whose, there) -> { if (!one || !there) clashing.add(whose); });
        }
    }

    private static String q(String name) { return '"' + name + '"'; }

    private static String qs(List<String> names) { return names.stream().map(Schema::q).collect(Collectors.joining(", ")); }

    private static String literal(String text) { return "'" + text.replace("'", "''") + "'"; }

    void run() {
        files = ChangeFiles.files(changeFiles, application);
        if (models.isEmpty() && files.isEmpty()) return;
        try (Connection c = pool.getConnection()) {
            mariadb = mysql && c.getMetaData().getDatabaseProductVersion().contains("MariaDB");
            if (postgres) lock(c);       // one instance at a time
            if (mysql && count(c, "select get_lock(" + MYSQL_LOCK + ", 300)") != 1) {
                throw new DataException("another instance has been changing the schema for 5 minutes");
            }
            try {
                if (apply) limit(c);
                attempts(c);
            } finally {
                if (apply && !patience.isZero()) {
                    if (postgres) {
                        if (!c.getAutoCommit()) c.setAutoCommit(true);
                        execute(c, "reset lock_timeout");
                    }
                    if (mysql) execute(c, "set session lock_wait_timeout = default");
                }
                if (mysql) execute(c, "do release_lock(" + MYSQL_LOCK + ")");
                if (postgres) {
                    if (!c.getAutoCommit()) c.setAutoCommit(true);
                    execute(c, "select pg_advisory_unlock(7358301)");
                }
            }
        } catch (SQLException e) {
            throw new DataException("cannot bring the schema up to date: " + e.getMessage(), e);
        }
    }

    /**
     * What waits for a lock holds back everyone who comes after it, so it does not wait long: it gives way, and tries again a
     * little later. H2 and SQLite have limits of their own.
     */
    private void limit(Connection c) throws SQLException {
        if (patience.isZero()) return;
        if (postgres) execute(c, "set lock_timeout = " + Math.max(1, patience.toMillis()));
        if (mysql) execute(c, "set session lock_wait_timeout = " + Math.max(1, Db.seconds(patience)));
    }

    private void attempts(Connection c) throws SQLException {
        Schema attempt = this;
        for (int tried = 1; ; tried++) {
            try {
                attempt.sync(c);
                return;
            } catch (SQLException | DataException e) {
                if (!apply || !inUse(e)) throw e;
                if (tried == ATTEMPTS) {
                    throw new DataException(e.getMessage() + "\nSomething else held a lock at each of " + ATTEMPTS + " tries, mostly a "
                            + "transaction that stays open. Start again, or set db.schema-lock-timeout", e);
                }
                LOG.log(System.Logger.Level.WARNING, "schema: something else holds a lock, trying again (" + tried + " of " + ATTEMPTS + ")");
                pause(patience.multipliedBy(Math.min(tried, 5)).dividedBy(2));
                attempt = again();      // from what the database and its record say now
            }
        }
    }

    private Schema again() {
        Schema next = new Schema(pool, models, byType, apply, drop, changeFiles, application, pending, patience);
        next.files = files;
        next.mariadb = mariadb;
        return next;
    }

    private boolean inUse(Throwable thrown) {
        for (Throwable e = thrown; e != null; e = e.getCause()) {
            if (!(e instanceof SQLException s)) continue;
            // no lock in time, or a deadlock
            if (postgres && ("55P03".equals(s.getSQLState()) || "40P01".equals(s.getSQLState()))) return true;
            if (mysql && (s.getErrorCode() == 1205 || s.getErrorCode() == 1213)) return true;
        }
        return false;
    }

    private static void pause(Duration time) {
        try {
            Thread.sleep(time);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DataException("interrupted while waiting to change the schema", e);
        }
    }

    private static void lock(Connection c) throws SQLException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(5);
        while (true) {
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select pg_try_advisory_lock(7358301)")) {
                r.next();
                if (r.getBoolean(1)) return;
            }
            if (System.nanoTime() > deadline) throw new DataException("another instance has been changing the schema for 5 minutes");
            pause(Duration.ofMillis(200));
        }
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    // ---- what is wanted

    private Map<String, Table> wanted() {
        Map<String, Table> out = new LinkedHashMap<>();
        for (Model<?> m : models) {
            Table t = new Table();
            t.name = m.table();
            List<Integer> keys = m.keys();
            for (Model.Field f : m.fields()) {
                if (f.id()) t.primary.add(f.name());
                t.columns.put(f.name(), new Column(f.name(), type(f), !f.nullable(), otherwise(f), f.constants(), false));
                if (f.id() && keys.size() == 1 && f.generated() && !f.type().equals("uuid")) t.identity = true;
            }
            for (Model.IndexOn i : m.indexes()) {
                String name = named(i.unique() ? "uq" : "ix", t.name, i.columns());
                t.indexes.put(name, new Index(name, i.unique(), i.columns()));
            }
            out.put(t.name, t);
        }
        for (Model<?> m : models) {
            for (Model.Relation r : m.relations()) {
                Model<?> other = byType.get(r.target());
                if (other == null) throw new DataException(m.table() + "." + r.name() + " points to a class that is not a @Table");
                Model<?> holder = r.many() ? other : m;
                Model<?> target = r.many() ? m : other;
                String name = named("fk", holder.table(), r.columns());
                List<String> targets = target.keys().stream().map(i -> target.fields().get(i).name()).toList();
                Key existing = out.get(holder.table()).keys.get(name);
                if (existing == null || existing.onDelete() == OnDelete.RESTRICT) {
                    out.get(holder.table()).keys.put(name, new Key(name, r.columns(), target.table(), targets, r.onDelete()));
                }
            }
        }
        return out;
    }

    private String type(Model.Field f) {
        return switch (f.type()) {
            case "string" -> "varchar(" + f.length() + ")";
            case "text" -> mysql ? "longtext" : "text";
            case "json" -> postgres ? "jsonb" : mysql ? "json" : "text";
            case "int" -> "integer";
            case "long" -> "bigint";
            case "short" -> "smallint";
            case "double" -> "double precision";
            case "float" -> mysql ? "float" : "real";      // "real" is eight bytes there
            case "decimal" -> "numeric(" + f.precision() + "," + f.scale() + ")";
            case "boolean" -> "boolean";
            case "uuid" -> sqlite ? "text" : mysql ? "char(36)" : "uuid";
            case "enum" -> "varchar(64)";
            case "date" -> "date";
            case "time" -> mysql || h2 ? "time(6)" : "time";       // whole seconds there, unless said
            case "datetime" -> mysql ? "datetime(6)" : "timestamp";
            case "instant", "offset" -> mysql ? "datetime(6)" : "timestamp with time zone";     // theirs ends in 2038
            case "bytes" -> sqlite ? "blob" : postgres ? "bytea" : mysql ? "longblob" : "varbinary";
            default -> throw new DataException("unknown column type " + f.type());
        };
    }

    private String otherwise(Model.Field f) {
        String value = f.otherwise();
        if (value == null) return null;
        return switch (f.type()) {
            case "int", "long", "short", "double", "float", "decimal" -> new java.math.BigDecimal(value.strip()).toPlainString();
            case "boolean" -> {
                if (!value.equals("true") && !value.equals("false")) throw new DataException(f.name() + ": a boolean default is true or false");
                yield sqlite ? value.equals("true") ? "1" : "0" : value;
            }
            case "instant", "offset" -> !value.equals("now") ? literal(value) : mysql ? "(utc_timestamp(6))" : "current_timestamp";
            case "datetime" -> !value.equals("now") ? literal(value) : mysql ? "current_timestamp(6)" : "current_timestamp";
            // MySQL takes a default for these only as an expression
            case "text", "bytes", "json" -> mysql ? "(" + literal(value) + ")" : literal(value);
            default -> literal(value);
        };
    }

    private String definition(Table t, Column c) {
        StringBuilder out = new StringBuilder(q(c.name())).append(' ').append(c.type());
        if (t.identity && t.primary.contains(c.name())) {
            // SQLite counts only a column declared exactly "integer primary key"
            if (sqlite) return q(c.name()) + " integer primary key";
            if (mysql) return out.append(" not null auto_increment").toString();
            out.append(" generated by default as identity");
        }
        if (c.otherwise() != null) out.append(" default ").append(c.otherwise());
        if (c.notNull()) out.append(" not null");
        return out.toString();
    }

    private String check(String table, Column c) {
        return "constraint " + q(named("ck", table, List.of(c.name()))) + " check (" + q(c.name()) + " in ("
                + c.constants().stream().map(Schema::literal).collect(Collectors.joining(", ")) + "))";
    }

    private static String foreign(Key k) {
        String action = switch (k.onDelete()) { case RESTRICT -> ""; case CASCADE -> " on delete cascade"; case SET_NULL -> " on delete set null"; };
        return "constraint " + q(k.name()) + " foreign key (" + qs(k.columns()) + ") references " + q(k.table()) + " (" + qs(k.targets()) + ")" + action;
    }

    private String create(Table t, String name) {
        List<String> parts = new ArrayList<>();
        for (Column c : t.columns.values()) parts.add(definition(t, c));
        if (!(sqlite && t.identity)) parts.add("primary key (" + qs(t.primary) + ")");
        for (Column c : t.columns.values()) if (!c.constants().isEmpty() && !c.removed()) parts.add(check(t.name, c));
        // SQLite cannot add a foreign key later, and takes one that points to a table not yet made
        if (sqlite) for (Key k : t.keys.values()) parts.add(foreign(k));
        return "create table " + q(name) + " (" + String.join(", ", parts) + ")" + options();
    }

    private String createIndex(String table, Index i) {
        return "create " + (i.unique() ? "unique " : "") + "index " + (mysql && !mariadb ? "" : "if not exists ")
                + q(i.name()) + " on " + q(table) + " (" + qs(i.columns()) + ")";
    }

    // ---- what is there

    private Map<String, Set<String>> existing(Connection c) throws SQLException {
        DatabaseMetaData meta = c.getMetaData();
        Map<String, Set<String>> out = new LinkedHashMap<>();
        String schema = c.getSchema();
        try (ResultSet tables = meta.getTables(c.getCatalog(), schema, "%", new String[] {"TABLE", "BASE TABLE"})) {
            while (tables.next()) if (in(tables, schema)) out.put(tables.getString("TABLE_NAME").toLowerCase(Locale.ROOT), new LinkedHashSet<>());
        }
        try (ResultSet columns = meta.getColumns(c.getCatalog(), schema, "%", "%")) {
            while (columns.next()) {
                if (!in(columns, schema)) continue;
                Set<String> of = out.get(columns.getString("TABLE_NAME").toLowerCase(Locale.ROOT));
                if (of != null) of.add(columns.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    /** The driver takes the schema for a pattern, in which {@code _} is any character. */
    private static boolean in(ResultSet described, String schema) throws SQLException {
        String theirs = described.getString("TABLE_SCHEM");
        return schema == null || theirs == null || theirs.equals(schema);
    }

    private static long count(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getLong(1);
        }
    }

    // ---- the record of what was applied: one line for each thing, fields split by tabs

    private static String join(List<String> parts) { return String.join(",", parts); }

    private static List<String> split(String s) { return s.isEmpty() ? List.of() : List.of(s.split(",")); }

    private static String escape(String s) {
        return s == null ? "\\0" : s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String unescape(String s) {
        if (s.equals("\\0")) return null;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\') {
                out.append(c);
                continue;
            }
            char n = s.charAt(++i);
            out.append(n == 't' ? '\t' : n == 'n' ? '\n' : n == 'r' ? '\r' : n);
        }
        return out.toString();
    }

    private static String write(Map<String, Table> tables) {
        StringBuilder out = new StringBuilder();
        for (Table t : tables.values().stream().sorted(java.util.Comparator.comparing(t -> t.name)).toList()) {
            out.append(String.join("\t", "T", t.name, String.valueOf(t.owned), String.valueOf(t.removed), join(t.primary), String.valueOf(t.identity)))
                    .append(t.unchecked.isEmpty() ? "" : "\t" + String.join(",", t.unchecked)).append('\n');
            for (Column c : t.columns.values()) {
                out.append(String.join("\t", "C", c.name(), c.type(), String.valueOf(c.notNull()), escape(c.otherwise()), join(c.constants()), String.valueOf(c.removed()))).append('\n');
            }
            for (Index i : t.indexes.values()) out.append(String.join("\t", "I", i.name(), String.valueOf(i.unique()), join(i.columns()))).append('\n');
            for (Key k : t.keys.values()) out.append(String.join("\t", "F", k.name(), join(k.columns()), k.table(), join(k.targets()), k.onDelete().name())).append('\n');
        }
        return out.toString();
    }

    private static Map<String, Table> read(String text) {
        Map<String, Table> out = new LinkedHashMap<>();
        Table t = null;
        for (String line : text.split("\n")) {
            if (line.isEmpty()) continue;
            String[] p = line.split("\t", -1);
            switch (p[0]) {
                case "T" -> {
                    t = new Table();
                    t.name = p[1];
                    t.owned = Boolean.parseBoolean(p[2]);
                    t.removed = Boolean.parseBoolean(p[3]);
                    t.primary.addAll(split(p[4]));
                    t.identity = Boolean.parseBoolean(p[5]);
                    if (p.length > 6) t.unchecked.addAll(split(p[6]));
                    out.put(t.name, t);
                }
                case "C" -> t.columns.put(p[1], new Column(p[1], p[2], Boolean.parseBoolean(p[3]), unescape(p[4]), split(p[5]), Boolean.parseBoolean(p[6])));
                case "I" -> t.indexes.put(p[1], new Index(p[1], Boolean.parseBoolean(p[2]), split(p[3])));
                case "F" -> t.keys.put(p[1], new Key(p[1], split(p[2]), p[3], split(p[4]), OnDelete.valueOf(p[5])));
                default -> throw new DataException("summer_schema has a line of an unknown kind: " + p[0]);
            }
        }
        return out;
    }

    // ---- the difference

    private void sync(Connection c) throws SQLException {
        Map<String, Set<String>> there = existing(c);
        String recorded = "";
        if (there.containsKey("summer_schema")) {
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select model from summer_schema where id = 1")) {
                if (r.next()) recorded = r.getString(1);
            }
        }
        Map<String, Table> known = read(recorded);
        state = read(recorded);
        // whether there is any data to correct: none of the application's tables, nor one it had before
        Stream<String> ours = Stream.concat(known.keySet().stream(), models.stream().flatMap(m -> Stream.of(m.table(), m.was())));
        boolean noTables = models.isEmpty() && known.isEmpty() ? there.keySet().stream().allMatch(t -> t.startsWith("summer_"))
                : ours.noneMatch(t -> t != null && there.containsKey(t));
        Set<String> record = there.get("summer_changes");
        changes = ChangeFiles.read(files, changeFiles, c, record, noTables, apply);

        clashes(known);
        Map<String, Table> target = wanted();

        for (Table t : target.values()) {
            Model<?> model = models.stream().filter(m -> m.table().equals(t.name)).findFirst().orElseThrow();
            String old = model.was();
            if (old != null && !there.containsKey(t.name) && there.containsKey(old)) {
                first.add(new Step("alter table " + q(old) + " rename to " + q(t.name), false, all -> renameTable(all, old, t.name)));
                there.put(t.name, there.remove(old));
                renameTable(known, old, t.name);
            } else if (old != null && there.containsKey(t.name) && !there.containsKey(old) && known.containsKey(old) && !known.containsKey(t.name)) {
                renameTable(known, old, t.name);        // a start that was killed got this far
                renameTable(state, old, t.name);
            }
            if (!there.containsKey(t.name)) {
                t.owned = true;
                // recorded before it is made: a table that is not there is made whatever the record says, one that is not recorded is not ours
                first.add(new Step(create(t, t.name), true, all -> {
                    Table made = new Table();
                    made.name = t.name;
                    made.owned = true;
                    made.identity = t.identity;
                    made.primary.addAll(t.primary);
                    made.columns.putAll(t.columns);
                    if (sqlite) made.keys.putAll(t.keys);
                    all.put(t.name, made);
                }));
                t.indexes.values().forEach(i -> last.add(addIndex(t, i)));
                if (!sqlite) t.keys.values().forEach(k -> last.add(addKey(t, k)));
            } else {
                alter(c, t, model, there.get(t.name), known.get(t.name));
            }
        }
        for (Table old : known.values()) {
            if (target.containsKey(old.name) || !there.containsKey(old.name)) continue;
            if (old.owned && drop) {
                if (!sqlite) old.keys.values().forEach(k -> first.add(on(old.name, dropKey(old.name, k.name()), x -> x.keys.remove(k.name()))));
                last.add(new Step("drop table " + q(old.name) + (postgres ? " cascade" : ""), false, all -> all.remove(old.name)));
            } else {
                old.removed = true;
                target.put(old.name, old);
                if (old.owned) kept.add("table " + old.name);
            }
        }

        if (!refused.isEmpty()) {
            throw new DataException("the schema cannot be changed without losing or breaking data:\n  " + String.join("\n  ", refused));
        }
        if (!kept.isEmpty()) LOG.log(System.Logger.Level.WARNING, "no longer in the application, and kept (db.schema-drop=true removes them): " + String.join(", ", kept));

        String now = write(target);
        // the record of an earlier version lacks columns
        List<String> missing = record == null ? List.of() : Stream.of("checksum varchar(64)", "stopped integer")
                .filter(column -> !record.contains(column.substring(0, column.indexOf(' ')))).toList();
        // the record alone being behind is nothing the application needs: check mode lets it start
        if (first.isEmpty() && changes.pending.isEmpty() && last.isEmpty() && builds.isEmpty()
                && (!apply || now.equals(recorded) && changes.record.isEmpty() && missing.isEmpty() && !changes.unfinished)) return;

        List<String> bookkeeping = new ArrayList<>();
        if (!there.containsKey("summer_schema")) {
            bookkeeping.add("create table summer_schema (id integer primary key, model " + (mysql ? "longtext" : "text") + " not null)" + options());
        }
        if (record == null) bookkeeping.add("create table summer_changes (name varchar(200) primary key, checksum varchar(64), stopped integer)" + options());
        missing.forEach(column -> bookkeeping.add("alter table summer_changes add column " + column));
        bookkeeping.addAll(changes.record);
        if (!apply) {
            List<String> script = new ArrayList<>(bookkeeping);
            first.forEach(s -> script.add(s.sql()));
            for (ChangeFiles.Change change : changes.pending) {
                script.addAll(change.todo());
                script.add(change.record(change.statements().size(), change.recorded()));
            }
            last.forEach(s -> script.add(s.sql()));
            builds.forEach(b -> script.add(concurrently(b)));     // before the record that names them
            if (changes.unfinished) script.add(changes.endNew());
            script.add("delete from summer_schema");
            script.add("insert into summer_schema (id, model) values (1, " + literal(now) + ")");
            StringBuilder text = new StringBuilder("-- Review, then run against the database (or start once with db.schema=apply).\n");
            if (sqlite) text.append("pragma foreign_keys = off;\n");
            if (mysql) text.append(Pool.MYSQL_MODE).append(";\n");
            text.append(sqlite || postgres ? "begin;\n" : "");
            for (String sql : script) {
                // their clients would cut a trigger or a procedure apart at its own semicolons
                if (mysql && sql.contains(";") && ChangeFiles.routine(sql)) text.append("delimiter //\n").append(sql).append("//\ndelimiter ;\n");
                else if (postgres && alone(sql)) text.append("commit;\n").append(sql).append(";\nbegin;\n");
                else text.append(sql).append(";\n");
            }
            text.append(sqlite || postgres ? "commit;\n" : "");
            if (sqlite) text.append("pragma foreign_keys = on;\n");
            try {
                if (pending.toAbsolutePath().getParent() != null) Files.createDirectories(pending.toAbsolutePath().getParent());
                Files.writeString(pending, text);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            throw new DataException("the database is not what the application needs. The statements to review are in "
                    + pending.toAbsolutePath() + " (db.schema=apply runs them at startup)");
        }
        // until they are there, the record must not name the indexes that are built afterwards
        builds.forEach(b -> target.get(b.table()).indexes.remove(b.index().name()));
        execute(c, bookkeeping, builds.isEmpty() ? now : write(target));
        for (Build b : builds) build(c, concurrently(b));
        if (!builds.isEmpty()) record(c, now);
    }

    /** Statements that PostgreSQL does not take inside a transaction. */
    private static final Pattern ALONE = Pattern.compile("(?is)(create\\s+(unique\\s+)?index|drop\\s+index|reindex(\\s*\\([^)]*\\))?\\s+(index|table|schema|database|system)"
            + "|alter\\s+table\\s+[^;]*?\\bdetach\\s+partition\\s+\\S+)\\s+concurrently\\b.*");
    private static final String NAME = "(?:\"(?:[^\"]|\"\")*\"|[\\w$]+)";
    private static final Pattern NEW_INDEX = Pattern.compile("(?is)create\\s+(?:unique\\s+)?index\\s+concurrently\\s+(?:if\\s+not\\s+exists\\s+)?"
            + "(?!on\\s)(" + NAME + ")\\s+on\\s+(?:only\\s+)?(" + NAME + "(?:\\." + NAME + ")?).*");

    private static boolean alone(String sql) { return ALONE.matcher(sql.strip()).matches(); }

    private String concurrently(Build b) { return createIndex(b.table(), b.index()).replaceFirst("index ", "index concurrently "); }

    /**
     * Outside a transaction, and without the limit on waiting: it waits for the transactions that are open, and holds nobody
     * back meanwhile. A build that fails leaves an index that PostgreSQL does not read, but a unique one still checks by, and
     * whose name is taken: it is cleared away, after this try and before the next one.
     */
    private void build(Connection c, String sql) throws SQLException {
        Matcher index = NEW_INDEX.matcher(sql.strip());
        boolean named = index.matches();
        if (named) dropUnusable(c, index.group(2), index.group(1));
        else if (sql.strip().regionMatches(true, 0, "create", 0, 6)) {
            throw new DataException("give the index a name (create index concurrently some_name on ...): a build that fails leaves "
                    + "an unusable index behind, and only by its name can Summer clear it away");
        }
        log(sql);
        execute(c, "set lock_timeout = 0");
        try {
            execute(c, sql);
        } catch (SQLException e) {
            DataException refusal = refusal(sql, e);
            // PostgreSQL goes on with a build when the application that asked for it is gone, and it may well have come to its end
            if ("42P07".equals(e.getSQLState())) {
                refusal = new DataException(refusal.getMessage() + " (if an earlier start was stopped while it built this index, write "
                        + "create index concurrently if not exists)", refusal);
            }
            if (named) {
                try {
                    dropUnusable(c, index.group(2), index.group(1));
                } catch (SQLException also) {
                    refusal.addSuppressed(also);
                }
            }
            throw refusal;
        } finally {
            execute(c, "reset lock_timeout");
            limit(c);
        }
    }

    private void dropUnusable(Connection c, String table, String name) throws SQLException {
        String stored = name.startsWith("\"") ? name.substring(1, name.length() - 1).replace("\"\"", "\"") : name.toLowerCase(Locale.ROOT);
        String found = null;
        try (PreparedStatement s = c.prepareStatement("select c.oid::regclass::text from pg_index i join pg_class c on c.oid = i.indexrelid "
                + "where not i.indisvalid and i.indrelid = to_regclass(?) and c.relname = ?")) {
            s.setString(1, table);
            s.setString(2, stored);
            try (ResultSet r = s.executeQuery()) {
                if (r.next()) found = r.getString(1);
            }
        }
        if (found == null) return;
        LOG.log(System.Logger.Level.WARNING, "schema: the build of the index " + found + " did not end: it is dropped");
        execute(c, "drop index concurrently if exists " + found);
    }

    private static void renameTable(Map<String, Table> all, String from, String to) {
        Table t = all.remove(from);
        if (t == null) return;
        t.name = to;
        t.columns.values().forEach(x -> { if (!x.constants().isEmpty() && !x.removed()) t.unchecked.add(x.name()); });
        all.put(to, t);
    }

    /** The record must not say what is not so. */
    private void changed(Connection c) throws SQLException {
        for (var column : trusted.entrySet()) {
            String table = column.getKey().getFirst();
            String name = column.getKey().getLast();
            if (described(c, table, name).equals(column.getValue().before())) {
                throw new DataException("a change file names " + table + "." + name + ", but the type of the column is still " + column.getValue().before());
            }
            if (state.get(table) != null) {
                column(name, x -> new Column(x.name(), column.getValue().type(), x.notNull(), x.otherwise(), x.constants(), x.removed())).accept(state.get(table));
            }
        }
        newKeys.forEach((table, key) -> {
            state.get(table).primary.clear();
            state.get(table).primary.addAll(key);
        });
    }

    private void execute(Connection c, List<String> bookkeeping, String now) throws SQLException {
        // off outside the transaction, or dropping a rebuilt table would delete the rows that point to it
        if (sqlite) execute(c, "pragma foreign_keys = off");
        boolean done = false;
        boolean whole = sqlite || postgres;        // the others commit each schema statement by itself
        // a file with a statement that runs alone commits what came before it, and the record has to say what that was
        boolean tracked = !whole || postgres && changes.statements().anyMatch(Schema::alone);
        try {
            if (whole) c.setAutoCommit(false);
            for (String sql : bookkeeping) step(c, sql);
            boolean marked = changes.fresh && tracked;
            if (marked && !changes.unfinished) step(c, changes.startNew());
            for (Step s : first) step(c, s, !tracked);
            if (!changes.pending.isEmpty()) {
                c.setAutoCommit(false);         // a file that only changes rows runs whole or not at all, everywhere
                for (ChangeFiles.Change change : changes.pending) run(c, change, whole);
                changed(c);
                if (!whole) c.setAutoCommit(true);
                if (tracked) record(c, write(state));
            }
            for (Step s : last) step(c, s, !tracked);
            record(c, now);
            if (marked) step(c, changes.endNew());
            if (sqlite && rebuilt) {
                try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("pragma foreign_key_check")) {
                    if (r.next()) throw new DataException("the change would leave rows of " + r.getString(1) + " pointing nowhere");
                }
            }
            if (!c.getAutoCommit()) c.commit();
            done = true;
        } finally {
            if (!c.getAutoCommit()) {
                if (!done) c.rollback();
                c.setAutoCommit(true);
            }
            if (sqlite) {
                execute(c, "pragma legacy_alter_table = off");
                execute(c, "pragma foreign_keys = on");
            }
        }
    }

    /** Statements that commit nothing by themselves, anywhere. */
    private static final Pattern ROWS = Pattern.compile("(?i)[\\s(]*(insert|update|delete|merge|replace|with|select|set)\\b");
    private static final Pattern SETTING = Pattern.compile("(?i)(set|use)\\b");

    /**
     * One change file. Where the whole run is one transaction, its line in the record is written at the end. Elsewhere it is
     * written before and after each statement that may commit, so that a start after a failure goes on where this one stopped.
     */
    private void run(Connection c, ChangeFiles.Change change, boolean whole) throws SQLException {
        List<String> statements = change.statements();
        boolean recorded = change.recorded();
        int saved = change.done();
        // what was set for the session is gone with it
        for (int i = 0; i < change.done(); i++) if (SETTING.matcher(statements.get(i)).lookingAt()) execute(c, statements.get(i));
        for (int i = change.done(); i < statements.size(); i++) {
            String sql = statements.get(i);
            boolean alone = postgres && alone(sql);
            boolean commits = alone || !whole && !ROWS.matcher(sql).lookingAt();
            // it may commit what came before, and this has to be part of that. One that runs alone is noted before it starts
            if (commits && (i > saved || alone && !recorded)) {
                execute(c, change.record(i, recorded));
                recorded = true;
            }
            if (alone) {
                c.commit();
                c.setAutoCommit(true);
                partly = true;
            } else {
                log(sql);
            }
            try {
                if (alone) build(c, sql);
                else execute(c, sql);
            } catch (SQLException | DataException e) {
                DataException refusal = e instanceof SQLException s ? DataException.of(sql, s) : (DataException) e;
                throw new DataException(changeFiles.resolve(change.name()) + ", statement " + (i + 1) + " of " + statements.size() + ": "
                        + refusal.getMessage() + (whole && !partly ? "\nNothing was changed: correct it and start again."
                        : "\nCorrect it and start again: what has run is not run again.")
                        + (changes.fresh ? " This database is new: if the file only corrects data that an older version left, make "
                        + "\"-- only for existing data\" its first line." : ""), refusal.getCause());
            }
            if (commits) {
                execute(c, change.record(i + 1, recorded));
                recorded = true;
                saved = i + 1;
                if (alone) c.setAutoCommit(false);
                else c.commit();
            }
        }
        if (!recorded || saved < statements.size()) execute(c, change.record(statements.size(), recorded));
        if (!whole) c.commit();
    }

    private static void log(String sql) {
        LOG.log(System.Logger.Level.INFO, "schema: " + (sql.length() > 300 ? sql.substring(0, 60) + "..." : sql));
    }

    private void step(Connection c, Step s, boolean whole) throws SQLException {
        if (whole) {
            step(c, s.sql());
            return;
        }
        String before = write(state);
        if (s.early()) {
            s.effect().accept(state);
            record(c, write(state));
            step(c, s.sql());
        } else {
            step(c, s.sql());
            s.effect().accept(state);
            if (!write(state).equals(before)) record(c, write(state));
        }
    }

    /** H2, MySQL and MariaDB: a start that was killed right after this statement had done it, and could not say so any more. */
    private static boolean alreadyDone(String sql, SQLException e) {
        int code = e.getErrorCode();
        if (sql.startsWith("drop index ") || sql.contains(" drop foreign key ")) return code == 1091;
        return (sql.startsWith("create ") || sql.contains(" add constraint "))
                && (Set.of(90045, 1061, 1826, 3822).contains(code) || code == 1005 && String.valueOf(e.getMessage()).contains("errno: 121"));
    }

    private void step(Connection c, String sql) {
        log(sql);
        try {
            execute(c, sql);
        } catch (SQLException e) {
            if ((h2 || mysql) && alreadyDone(sql, e)) return;
            throw refusal(sql, e);
        }
    }

    private static DataException refusal(String sql, SQLException e) {
        DataException refusal = DataException.of(sql, e);
        if (refusal instanceof DataException.Duplicate && sql.startsWith("create unique index ")) {
            return new DataException("rows that are there already have the same value where " + sql.substring(sql.indexOf(" on ") + 4)
                    + " has to be unique: " + CHANGE_FILE + "corrects them", refusal);
        }
        return refusal;
    }

    /** Never without a record, not even for a moment: what Summer made would no longer be its own. */
    private static void record(Connection c, String text) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("update summer_schema set model = ? where id = 1")) {
            s.setString(1, text);
            if (s.executeUpdate() > 0 || count(c, "select count(*) from summer_schema") > 0) return;      // MySQL may count only what differs
        }
        try (PreparedStatement s = c.prepareStatement("insert into summer_schema (id, model) values (1, ?)")) {
            s.setString(1, text);
            s.executeUpdate();
        }
    }

    /** Whether a change file that has yet to run has a statement about this column: what Summer will not do itself is then taken as done by it. */
    private boolean handled(String table, String column) {
        Pattern both = Pattern.compile("(?is)(?=.*\\b" + Pattern.quote(table) + "\\b).*\\b" + Pattern.quote(column) + "\\b.*");
        return changes.statements().anyMatch(s -> both.matcher(s).matches());
    }

    /** Columns whose type a change file is to change, and how the database described them before. */
    private final Map<List<String>, Trusted> trusted = new LinkedHashMap<>();

    private record Trusted(String before, String type) { }

    /** Tables whose primary key a change file is to change. */
    private final Map<String, List<String>> newKeys = new LinkedHashMap<>();

    private static String described(Connection c, String table, String column) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select " + q(column) + " from " + q(table) + " where 1 = 0")) {
            var meta = r.getMetaData();
            return meta.getColumnTypeName(1) + "(" + meta.getPrecision(1) + "," + meta.getScale(1) + ")";
        }
    }

    /** Whether the column has this type already: changed by hand, or by a change file in a start that was killed. */
    private boolean is(Connection c, String table, String column, String type) throws SQLException {
        if (sqlite) return false;           // changes there are made as a whole
        if (mysql) {
            String sql = "select column_type from information_schema.columns where table_schema = database() and table_name = ? and column_name = ?";
            try (PreparedStatement s = c.prepareStatement(sql)) {
                s.setString(1, table);
                s.setString(2, column);
                try (ResultSet r = s.executeQuery()) {
                    String theirs = switch (type) {
                        case "integer" -> "int";
                        case "boolean" -> "tinyint(1)";
                        case "double precision" -> "double";
                        case "json" -> mariadb ? "longtext" : "json";
                        default -> type.replace("numeric(", "decimal(");
                    };
                    // MariaDB gives whole numbers a display width: int(11)
                    return r.next() && (theirs.endsWith("int") ? r.getString(1).replaceAll("\\(\\d+\\)$", "") : r.getString(1)).equalsIgnoreCase(theirs);
                }
            }
        }
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select " + q(column) + ", cast(null as " + type + ") from " + q(table) + " where 1 = 0")) {
            var meta = r.getMetaData();
            return meta.getColumnTypeName(1).equals(meta.getColumnTypeName(2)) && meta.getPrecision(1) == meta.getPrecision(2) && meta.getScale(1) == meta.getScale(2);
        }
    }

    private static Set<String> primary(Connection c, String table) throws SQLException {
        Set<String> out = new LinkedHashSet<>();
        try (ResultSet r = c.getMetaData().getPrimaryKeys(c.getCatalog(), c.getSchema(), table)) {
            while (r.next()) out.add(r.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
        }
        return out;
    }

    private static final String CHANGE_FILE = "write a change file (src/main/resources/db/changes/0001-name.sql) that ";

    private void alter(Connection c, Table t, Model<?> model, Set<String> columns, Table old) throws SQLException {
        t.owned = old != null && old.owned;
        boolean rebuild = false;
        boolean afterChanges = false;       // SQLite: the change files prepare what the rebuilt table takes
        Map<String, String> renamedColumns = new LinkedHashMap<>();         // new name to old
        Map<String, Map<String, String>> renamedConstants = new LinkedHashMap<>();
        List<Step> alterations = new ArrayList<>();
        List<Step> constraints = new ArrayList<>();
        long rows = count(c, "select count(*) from " + q(columns.isEmpty() ? t.name : currentName(t.name)));

        for (Model.Field f : model.fields()) {
            Column want = t.columns.get(f.name());
            String was = f.was();
            if (was != null && old != null && columns.contains(f.name()) && !columns.contains(was) && !old.columns.containsKey(f.name()) && old.columns.containsKey(was)) {
                old.renameColumn(was, f.name());        // a start that was killed got this far
                state.get(currentName(t.name)).renameColumn(was, f.name());
            }
            String present = columns.contains(f.name()) ? f.name() : was != null && columns.contains(was) ? was : null;
            if (present == null) {
                if (want.notNull() && want.otherwise() == null && rows > 0) {
                    refused.add(t.name + "." + f.name() + " is required and the table has rows: give it a @Default, or make it @Nullable");
                } else if (sqlite && (want.notNull() && want.otherwise() == null || "current_timestamp".equals(want.otherwise()) || !want.constants().isEmpty() || t.primary.contains(f.name()))) {
                    rebuild = true;
                } else {
                    alterations.add(new Step("alter table " + q(t.name) + " add column " + definition(t, want), true, all -> {
                        if (all.get(t.name) == null) return;
                        all.get(t.name).columns.put(want.name(), want);
                        if (!want.constants().isEmpty()) all.get(t.name).unchecked.add(want.name());
                    }));
                    if (!want.constants().isEmpty()) constraints.add(addCheck(t, want));
                }
                continue;
            }
            Column had = old == null ? null : old.columns.get(present);
            // a check keeps its name through a rename, and would be in the way of the next thing of that name
            boolean recheck = !sqlite && had != null && (!had.constants().equals(want.constants())
                    || !want.constants().isEmpty() && (old.unchecked.contains(present) || !present.equals(f.name())));
            // before the column is renamed: MySQL will not rename one that a check names
            if (recheck && !had.constants().isEmpty()) dropChecks(c, t, had, first);
            if (!present.equals(f.name())) {
                first.add(on(t.name, "alter table " + q(t.name) + " rename column " + q(present) + " to " + q(f.name()), x -> x.renameColumn(present, f.name())));
                renamedColumns.put(f.name(), present);
            }
            if (had == null) continue;          // not ours to judge: the table was there before Summer
            boolean later = false;              // required only once a change file has filled it
            boolean modify = false;             // MySQL changes a column by saying all of it again
            if (!had.type().equals(want.type()) && !is(c, currentName(t.name), present, want.type())) {
                boolean handled = !widens(had.type(), want.type()) && handled(t.name, f.name());
                if (!widens(had.type(), want.type()) && !handled) {
                    refused.add(t.name + "." + f.name() + " changes from " + had.type() + " to " + want.type() + ": " + CHANGE_FILE + "changes it");
                } else if (handled && !sqlite) {
                    trusted.put(List.of(t.name, f.name()), new Trusted(described(c, currentName(t.name), present), want.type()));
                } else if (sqlite) {
                    afterChanges |= handled;
                    rebuild = true;
                } else if (mysql) {
                    modify = true;
                } else {
                    alterations.add(on(t.name, "alter table " + q(t.name) + " alter column " + q(f.name()) + (postgres ? " type " : " set data type ") + want.type(),
                            column(f.name(), x -> new Column(x.name(), want.type(), x.notNull(), x.otherwise(), x.constants(), x.removed()))));
                }
            }
            if (had.notNull() != want.notNull() && !t.primary.contains(f.name())) {
                Consumer<Table> required = column(f.name(), x -> new Column(x.name(), x.type(), want.notNull(), x.otherwise(), x.constants(), x.removed()));
                boolean empty = want.notNull() && count(c, "select count(*) from " + q(currentName(t.name)) + " where " + q(present) + " is null") > 0;
                if (empty && !handled(t.name, f.name())) {
                    refused.add(t.name + "." + f.name() + " becomes required and has empty values: " + CHANGE_FILE + "fills them");
                } else if (empty && !sqlite) {
                    later = true;
                    last.add(on(t.name, "alter table " + q(t.name) + (mysql ? " modify column " + definition(t, want) : " alter column " + q(f.name()) + " set not null"), required));
                } else if (sqlite) {
                    afterChanges |= empty;
                    rebuild = true;
                } else if (mysql) {
                    modify = true;
                } else {
                    alterations.add(on(t.name, "alter table " + q(t.name) + " alter column " + q(f.name()) + (want.notNull() ? " set" : " drop") + " not null", required));
                }
            }
            if (!java.util.Objects.equals(had.otherwise(), want.otherwise())) {
                if (sqlite) rebuild = true;
                else if (mysql) modify = true;
                else alterations.add(on(t.name, "alter table " + q(t.name) + " alter column " + q(f.name())
                        + (want.otherwise() == null ? " drop default" : " set default " + want.otherwise()),
                        column(f.name(), x -> new Column(x.name(), x.type(), x.notNull(), want.otherwise(), x.constants(), x.removed()))));
            }
            if (modify) {
                Column to = later ? new Column(want.name(), want.type(), false, want.otherwise(), want.constants(), false) : want;
                Step change = on(t.name, "alter table " + q(t.name) + " modify column " + definition(t, to),
                        column(f.name(), x -> new Column(x.name(), to.type(), to.notNull(), to.otherwise(), x.constants(), x.removed())));
                // the type a change file is to change stays as it is until then
                (trusted.containsKey(List.of(t.name, f.name())) ? last : alterations).add(change);
            }
            if (!had.constants().equals(want.constants())) {
                Map<String, String> renames = new LinkedHashMap<>();         // old constant to new
                f.renamed().forEach((now, before) -> {
                    if (had.constants().contains(before) && !want.constants().contains(before)) renames.put(before, now);
                });
                for (String constant : had.constants()) {
                    if (want.constants().contains(constant) || renames.containsKey(constant)) continue;
                    long used = count(c, "select count(*) from " + q(currentName(t.name)) + " where " + q(present) + " = " + literal(constant));
                    if (used > 0) refused.add(t.name + "." + f.name() + ": " + used + " rows are " + constant
                            + ", which is gone: mark the constant that replaces it with @Was(\"" + constant + "\")");
                }
                if (sqlite) {
                    rebuild = true;
                    if (!renames.isEmpty()) renamedConstants.put(f.name(), renames);
                } else {
                    renames.forEach((before, after) -> alterations.add(on(t.name, "update " + q(t.name) + " set " + q(f.name()) + " = " + literal(after)
                            + " where " + q(f.name()) + " = " + literal(before))));
                }
            }
            if (recheck && !want.constants().isEmpty()) alterations.add(addCheck(t, want));
        }

        if (old != null && !old.primary.isEmpty()) {
            Set<String> before = new LinkedHashSet<>();
            old.primary.forEach(k -> before.add(renamedColumns.entrySet().stream().filter(e -> e.getValue().equals(k)).map(Map.Entry::getKey).findFirst().orElse(k)));
            Set<String> wanted = new LinkedHashSet<>();
            t.primary.forEach(k -> wanted.add(renamedColumns.getOrDefault(k, k)));
            if (before.equals(new LinkedHashSet<>(t.primary)) || wanted.equals(primary(c, currentName(t.name)))) {
                // as it was, or changed already
            } else if (handled(t.name, "primary")) {
                newKeys.put(t.name, t.primary);
            } else {
                refused.add(t.name + ": its @Id was " + before + " and is now " + t.primary + ": " + CHANGE_FILE + "replaces the primary key");
            }
        }

        // what Summer made and the class no longer has
        if (old != null) {
            for (Column had : old.columns.values()) {
                if (t.columns.containsKey(had.name()) || renamedColumns.containsValue(had.name()) || !columns.contains(had.name())) continue;
                if (drop && t.owned) {
                    if (sqlite) rebuild = true;
                    else {
                        if (!had.constants().isEmpty()) dropChecks(c, t, had, last);
                        last.add(on(t.name, "alter table " + q(t.name) + " drop column " + q(had.name()), x -> {
                            x.columns.remove(had.name());
                            x.unchecked.remove(had.name());
                        }));
                    }
                } else {
                    // kept, but an insert that does not name it must still work
                    if (had.notNull()) {
                        Consumer<Table> free = column(had.name(), x -> new Column(x.name(), x.type(), false, x.otherwise(), x.constants(), true));
                        if (sqlite) rebuild = true;
                        else if (mysql) alterations.add(on(t.name, "alter table " + q(t.name) + " modify column "
                                + definition(t, new Column(had.name(), had.type(), false, had.otherwise(), had.constants(), true)), free));
                        else alterations.add(on(t.name, "alter table " + q(t.name) + " alter column " + q(had.name()) + " drop not null", free));
                    }
                    t.columns.put(had.name(), new Column(had.name(), had.type(), false, had.otherwise(), had.constants(), true));
                    kept.add("column " + t.name + "." + had.name());
                }
            }
        }

        Map<String, Index> before = old == null ? Map.of() : old.indexes;
        Map<String, Key> had = old == null ? Map.of() : old.keys;
        // keys before indexes: MySQL will not drop an index that a key still uses
        if (old != null && !sqlite) {
            for (Key k : had.values()) if (!k.equals(t.keys.get(k.name()))) first.add(on(t.name, dropKey(t.name, k.name()), x -> x.keys.remove(k.name())));
        }
        for (Index i : before.values()) {
            if (i.equals(t.indexes.get(i.name()))) continue;
            first.add(on(t.name, mysql ? "drop index " + (mariadb ? "if exists " : "") + q(i.name()) + " on " + q(t.name) : "drop index if exists " + q(i.name()),
                    x -> x.indexes.remove(i.name())));
        }
        // PostgreSQL builds an index while holding every write back, unless asked to build it beside them
        boolean beside = postgres && rows > 0 && !partitioned(c, currentName(t.name));
        List<Step> indexes = new ArrayList<>();
        for (Index i : t.indexes.values()) {
            if (i.equals(before.get(i.name()))) continue;
            if (beside) builds.add(new Build(t.name, i));
            else indexes.add(addIndex(t, i));
        }

        if (old != null && !had.equals(t.keys)) {
            if (sqlite) {
                rebuild = true;
            } else {
                for (Key k : t.keys.values()) if (!k.equals(had.get(k.name()))) constraints.add(addKey(t, k));
            }
        }

        if (!rebuild) {
            first.addAll(alterations);
            // MySQL makes an index of its own for a key that finds none, so ours come first there
            if (mysql) last.addAll(indexes);
            last.addAll(constraints);
            if (!mysql) last.addAll(indexes);
            return;
        }
        if (!t.owned) {
            refused.add(t.name + " was not made by Summer and SQLite would have to rebuild it: write a change file");
            return;
        }
        rebuild(c, t, old, columns, renamedColumns, renamedConstants, afterChanges ? last : first);
    }

    /** Such a table takes no index beside the writing. */
    private static boolean partitioned(Connection c, String table) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("select count(*) from pg_class where oid = to_regclass(?) and relkind = 'p'")) {
            s.setString(1, q(table));
            try (ResultSet r = s.executeQuery()) {
                return r.next() && r.getInt(1) > 0;
            }
        }
    }

    /** The name the table has now, before any statement of this run. */
    private String currentName(String name) {
        for (Step step : first) {
            String s = step.sql();
            if (s.startsWith("alter table ") && s.endsWith(" rename to " + q(name))) return s.substring(13, s.indexOf('"', 13));
        }
        return name;
    }

    private static boolean widens(String from, String to) {
        if (from.startsWith("varchar(") && (to.equals("text") || to.equals("longtext"))) return true;
        if (from.startsWith("varchar(") && to.startsWith("varchar(")) return length(to) > length(from);
        if (from.equals("time") && to.equals("time(6)")) return true;
        return from.equals("smallint") && (to.equals("integer") || to.equals("bigint")) || from.equals("integer") && to.equals("bigint");
    }

    private static int length(String type) { return Integer.parseInt(type.substring(type.indexOf('(') + 1, type.indexOf(')'))); }

    /** SQLite alters very little: a new table, the rows copied over, the old one dropped. */
    private void rebuild(Connection c, Table t, Table old, Set<String> columns, Map<String, String> renamedColumns,
                         Map<String, Map<String, String>> renamedConstants, List<Step> to) throws SQLException {
        rebuilt = true;
        // columns somebody added by hand come along as they are
        Table made = new Table();
        made.name = t.name;
        made.identity = t.identity;
        made.primary.addAll(t.primary);
        made.columns.putAll(t.columns);
        made.keys.putAll(t.keys);
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("pragma table_info(" + q(currentName(t.name)) + ")")) {
            while (r.next()) {
                String name = r.getString("name").toLowerCase(Locale.ROOT);
                if (made.columns.containsKey(name) || renamedColumns.containsValue(name)) continue;
                if (drop && old.columns.containsKey(name)) continue;
                String otherwise = r.getString("dflt_value");       // an expression comes without the brackets it needs
                made.columns.put(name, new Column(name, r.getString("type"), false, otherwise == null ? null : "(" + otherwise + ")", List.of(), true));
            }
        }
        // so do the indexes and triggers of others, which go with the old table
        List<String> theirs = new ArrayList<>();
        String now = currentName(t.name);
        try (PreparedStatement s = c.prepareStatement("select name, sql from sqlite_master where type in ('index', 'trigger') and sql is not null and lower(tbl_name) = ?")) {
            s.setString(1, now);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    String sql = r.getString(2);
                    if (old.indexes.containsKey(r.getString(1)) || t.indexes.containsKey(r.getString(1))) continue;
                    if (old.columns.keySet().stream().anyMatch(x -> !made.columns.containsKey(x) && !renamedColumns.containsValue(x) && mentions(sql, x))) continue;
                    String renamed = renamed(sql, now, t.name);
                    for (var column : renamedColumns.entrySet()) renamed = renamed(renamed, column.getValue(), column.getKey());
                    theirs.add(renamed);
                }
            }
        }
        if (to == last) {       // and the indexes that a change file makes before that
            Pattern index = Pattern.compile("(?is)create\\s+(unique\\s+)?index\\b.*?\\bon\\s+[\"`]?" + Pattern.quote(t.name) + "\\b.*");
            changes.statements().filter(sql -> index.matcher(sql).matches()).forEach(theirs::add);
        }
        List<String> into = new ArrayList<>();
        List<String> from = new ArrayList<>();
        for (Column column : made.columns.values()) {
            // renames ran before, so the old table already has the new names
            boolean present = columns.contains(column.name()) || renamedColumns.containsKey(column.name());
            if (!present) continue;
            into.add(q(column.name()));
            Map<String, String> constants = renamedConstants.get(column.name());
            if (constants == null) {
                from.add(q(column.name()));
            } else {
                StringBuilder expression = new StringBuilder("case " + q(column.name()));
                constants.forEach((before, after) -> expression.append(" when ").append(literal(before)).append(" then ").append(literal(after)));
                from.add(expression.append(" else ").append(q(column.name())).append(" end").toString());
            }
        }
        String next = "summer_new_" + t.name;
        to.add(on(t.name, create(made, next)));
        to.add(on(t.name, "insert into " + q(next) + " (" + String.join(", ", into) + ") select " + String.join(", ", from) + " from " + q(t.name)));
        to.add(on(t.name, "drop table " + q(t.name)));
        // or a view that reads the table would stop the rename
        to.add(on(t.name, "pragma legacy_alter_table = on"));
        to.add(on(t.name, "alter table " + q(next) + " rename to " + q(t.name)));
        to.add(on(t.name, "pragma legacy_alter_table = off"));
        for (String sql : theirs) to.add(on(t.name, sql));
        t.indexes.values().forEach(i -> last.add(addIndex(t, i)));
    }

    /** The statement with another name in place of this one, but not inside a text. */
    private static String renamed(String sql, String from, String to) {
        if (from.equals(to)) return sql;
        return Pattern.compile("(?i)'[^']*'|\\b" + Pattern.quote(from) + "\\b").matcher(sql)
                .replaceAll(m -> java.util.regex.Matcher.quoteReplacement(m.group().startsWith("'") ? m.group() : to));
    }
}
