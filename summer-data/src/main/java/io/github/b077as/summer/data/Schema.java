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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
    }

    private final Pool pool;
    private final List<Model<?>> models;
    private final Map<Class<?>, Model<?>> byType;
    private final boolean apply;
    private final boolean drop;
    private final Path changeFiles;
    private final Path pending;
    private final boolean sqlite;
    private final boolean postgres;
    private final boolean mysql;
    /** Known once connected: MariaDB and MySQL differ in a few words, whichever driver is used. */
    private boolean mariadb;

    private static final String MYSQL_LOCK = "concat('summer_', left(database(), 50))";

    private final List<String> first = new ArrayList<>();
    private final List<String> data = new ArrayList<>();
    private final List<String> last = new ArrayList<>();
    private final List<String> refused = new ArrayList<>();
    private final List<String> kept = new ArrayList<>();
    private boolean rebuilt;

    Schema(Pool pool, List<Model<?>> models, Map<Class<?>, Model<?>> byType, boolean apply, boolean drop, Path changeFiles, Path pending) {
        this.pool = pool;
        this.models = models;
        this.byType = byType;
        this.apply = apply;
        this.drop = drop;
        this.changeFiles = changeFiles;
        this.pending = pending;
        this.sqlite = pool.sqlite();
        this.postgres = pool.kind().equals("jdbc:postgresql");
        this.mysql = pool.mysql();
    }

    private String options() {
        // compared byte by byte, as the others compare: "Ann" and "ann" are two names
        return mysql ? " engine=InnoDB default charset=utf8mb4 collate=" + (mariadb ? "utf8mb4_nopad_bin" : "utf8mb4_0900_bin") : "";
    }

    private String dropKey(String table, String key) {
        return "alter table " + q(table) + (mysql ? " drop foreign key " : " drop constraint if exists ") + q(key);
    }

    private String dropCheck(String table, String column) {
        return "alter table " + q(table) + " drop constraint " + (mysql && !mariadb ? "" : "if exists ") + q("ck_" + table + "_" + column);
    }

    private static String q(String name) { return '"' + name + '"'; }

    private static String qs(List<String> names) { return names.stream().map(Schema::q).collect(Collectors.joining(", ")); }

    private static String literal(String text) { return "'" + text.replace("'", "''") + "'"; }

    void run() {
        if (models.isEmpty() && !Files.isDirectory(changeFiles)) return;
        try (Connection c = pool.getConnection()) {
            mariadb = mysql && c.getMetaData().getDatabaseProductVersion().contains("MariaDB");
            if (postgres) lock(c);       // one instance at a time
            if (mysql && count(c, "select get_lock(" + MYSQL_LOCK + ", 300)") != 1) {
                throw new DataException("another instance has been changing the schema for 5 minutes");
            }
            try {
                sync(c);
            } finally {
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

    private static void lock(Connection c) throws SQLException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(5);
        while (true) {
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select pg_try_advisory_lock(7358301)")) {
                r.next();
                if (r.getBoolean(1)) return;
            }
            if (System.nanoTime() > deadline) throw new DataException("another instance has been changing the schema for 5 minutes");
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DataException("interrupted while waiting to change the schema", e);
            }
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
                String name = (i.unique() ? "uq_" : "ix_") + t.name + "_" + String.join("_", i.columns());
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
                String name = "fk_" + holder.table() + "_" + String.join("_", r.columns());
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
            case "time" -> mysql ? "time(6)" : "time";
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
            case "text", "bytes" -> mysql ? "(" + literal(value) + ")" : literal(value);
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

    private static String check(String table, Column c) {
        return "constraint " + q("ck_" + table + "_" + c.name()) + " check (" + q(c.name()) + " in ("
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
            while (tables.next()) out.put(tables.getString("TABLE_NAME").toLowerCase(Locale.ROOT), new LinkedHashSet<>());
        }
        try (ResultSet columns = meta.getColumns(c.getCatalog(), schema, "%", "%")) {
            while (columns.next()) {
                Set<String> of = out.get(columns.getString("TABLE_NAME").toLowerCase(Locale.ROOT));
                if (of != null) of.add(columns.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
        }
        return out;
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
            out.append(String.join("\t", "T", t.name, String.valueOf(t.owned), String.valueOf(t.removed), join(t.primary), String.valueOf(t.identity))).append('\n');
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
        Map<String, Table> target = wanted();

        for (Table t : target.values()) {
            Model<?> model = models.stream().filter(m -> m.table().equals(t.name)).findFirst().orElseThrow();
            String old = model.was();
            if (old != null && !there.containsKey(t.name) && there.containsKey(old)) {
                first.add("alter table " + q(old) + " rename to " + q(t.name));
                there.put(t.name, there.remove(old));
                Table was = known.remove(old);
                if (was != null) {
                    was.name = t.name;
                    known.put(t.name, was);
                }
            }
            if (!there.containsKey(t.name)) {
                t.owned = true;
                first.add(create(t, t.name));
                t.indexes.values().forEach(i -> last.add(createIndex(t.name, i)));
                if (!sqlite) t.keys.values().forEach(k -> last.add("alter table " + q(t.name) + " add " + foreign(k)));
            } else {
                alter(c, t, model, there.get(t.name), known.get(t.name));
            }
        }
        for (Table old : known.values()) {
            if (target.containsKey(old.name) || !there.containsKey(old.name)) continue;
            if (old.owned && drop) {
                if (!sqlite) old.keys.values().forEach(k -> first.add(dropKey(old.name, k.name())));
                last.add("drop table " + q(old.name) + (postgres ? " cascade" : ""));
            } else {
                old.removed = true;
                target.put(old.name, old);
                if (old.owned) kept.add("table " + old.name);
            }
        }

        List<String> applied = new ArrayList<>();
        if (there.containsKey("summer_changes")) {
            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select name from summer_changes")) {
                while (r.next()) applied.add(r.getString(1));
            }
        }
        for (Path file : files()) {
            String name = file.getFileName().toString();
            if (applied.contains(name)) continue;
            try {
                data.addAll(statements(Files.readString(file, StandardCharsets.UTF_8)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            data.add("insert into summer_changes (name) values (" + literal(name) + ")");
        }

        if (!refused.isEmpty()) {
            throw new DataException("the schema cannot be changed without losing or breaking data:\n  " + String.join("\n  ", refused));
        }
        if (!kept.isEmpty()) LOG.log(System.Logger.Level.WARNING, "no longer in the application, and kept (db.schema-drop=true removes them): " + String.join(", ", kept));

        String now = write(target);
        List<String> all = new ArrayList<>(first);
        all.addAll(data);
        all.addAll(last);
        // the record alone being behind is nothing the application needs: check mode lets it start
        if (all.isEmpty() && (now.equals(recorded) || !apply)) return;

        List<String> bookkeeping = new ArrayList<>();
        if (!there.containsKey("summer_schema")) {
            bookkeeping.add("create table summer_schema (id integer primary key, model " + (mysql ? "longtext" : "text") + " not null)" + options());
        }
        if (!there.containsKey("summer_changes")) bookkeeping.add("create table summer_changes (name varchar(200) primary key)" + options());
        List<String> script = new ArrayList<>(bookkeeping);
        script.addAll(all);
        script.add("delete from summer_schema");
        script.add("insert into summer_schema (id, model) values (1, " + literal(now) + ")");

        if (!apply) {
            StringBuilder text = new StringBuilder("-- Review, then run against the database (or start once with db.schema=apply).\n");
            if (sqlite) text.append("pragma foreign_keys = off;\n");
            if (mysql) text.append(Pool.MYSQL_MODE).append(";\n");
            text.append(sqlite || postgres ? "begin;\n" : "");
            script.forEach(s -> text.append(s).append(";\n"));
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
        execute(c, script);
    }

    private void execute(Connection c, List<String> script) throws SQLException {
        // off outside the transaction, or dropping a rebuilt table would delete the rows that point to it
        if (sqlite) execute(c, "pragma foreign_keys = off");
        boolean done = false;
        String running = "";
        try {
            if (sqlite || postgres) c.setAutoCommit(false);        // H2, MySQL and MariaDB commit each schema statement by itself
            for (String sql : script) {
                running = sql;
                LOG.log(System.Logger.Level.INFO, "schema: " + (sql.length() > 300 || sql.startsWith("insert into summer_schema") ? sql.substring(0, Math.min(60, sql.length())) + "..." : sql));
                execute(c, sql);
            }
            if (sqlite && rebuilt) {
                try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("pragma foreign_key_check")) {
                    if (r.next()) throw new DataException("the change would leave rows of " + r.getString(1) + " pointing nowhere");
                }
            }
            if (!c.getAutoCommit()) c.commit();
            done = true;
        } catch (SQLException e) {
            throw DataException.of(running, e);
        } finally {
            if (!c.getAutoCommit()) {
                if (!done) c.rollback();
                c.setAutoCommit(true);
            }
            if (sqlite) execute(c, "pragma foreign_keys = on");
        }
    }

    private void alter(Connection c, Table t, Model<?> model, Set<String> columns, Table old) throws SQLException {
        t.owned = old != null && old.owned;
        boolean rebuild = false;
        Map<String, String> renamedColumns = new LinkedHashMap<>();         // new name to old
        Map<String, Map<String, String>> renamedConstants = new LinkedHashMap<>();
        List<String> alterations = new ArrayList<>();
        List<String> constraints = new ArrayList<>();
        Set<String> uncheckedRenames = new LinkedHashSet<>();
        long rows = count(c, "select count(*) from " + q(columns.isEmpty() ? t.name : currentName(t.name)));

        for (Model.Field f : model.fields()) {
            Column want = t.columns.get(f.name());
            String was = f.was();
            String present = columns.contains(f.name()) ? f.name() : was != null && columns.contains(was) ? was : null;
            if (present == null) {
                if (want.notNull() && want.otherwise() == null && rows > 0) {
                    refused.add(t.name + "." + f.name() + " is required and the table has rows: give it a @Default, or make it @Nullable");
                } else if (sqlite && (want.notNull() && want.otherwise() == null || "current_timestamp".equals(want.otherwise()) || !want.constants().isEmpty() || t.primary.contains(f.name()))) {
                    rebuild = true;
                } else {
                    alterations.add("alter table " + q(t.name) + " add column " + definition(t, want));
                    if (!want.constants().isEmpty()) constraints.add("alter table " + q(t.name) + " add " + check(t.name, want));
                }
                continue;
            }
            if (!present.equals(f.name())) {
                // MySQL will not rename a column that a check names: it goes first and comes back under the new name
                if (mysql && old != null && old.columns.containsKey(present) && !old.columns.get(present).constants().isEmpty()) {
                    first.add(dropCheck(t.name, present));
                    uncheckedRenames.add(f.name());
                }
                first.add("alter table " + q(t.name) + " rename column " + q(present) + " to " + q(f.name()));
                renamedColumns.put(f.name(), present);
            }
            Column had = old == null ? null : old.columns.get(present);
            if (had == null) continue;          // not ours to judge: the table was there before Summer
            boolean modify = false;             // MySQL changes a column by saying all of it again
            if (!had.type().equals(want.type())) {
                if (!widens(had.type(), want.type())) {
                    refused.add(t.name + "." + f.name() + " changes from " + had.type() + " to " + want.type() + ": write a change file");
                } else if (sqlite) {
                    rebuild = true;
                } else if (mysql) {
                    modify = true;
                } else {
                    alterations.add("alter table " + q(t.name) + " alter column " + q(f.name()) + (postgres ? " type " : " set data type ") + want.type());
                }
            }
            if (had.notNull() != want.notNull() && !t.primary.contains(f.name())) {
                if (want.notNull() && count(c, "select count(*) from " + q(currentName(t.name)) + " where " + q(present) + " is null") > 0) {
                    refused.add(t.name + "." + f.name() + " becomes required and has empty values: fill them with a change file first");
                } else if (sqlite) {
                    rebuild = true;
                } else if (mysql) {
                    modify = true;
                } else {
                    alterations.add("alter table " + q(t.name) + " alter column " + q(f.name()) + (want.notNull() ? " set" : " drop") + " not null");
                }
            }
            if (!java.util.Objects.equals(had.otherwise(), want.otherwise())) {
                if (sqlite) rebuild = true;
                else if (mysql) modify = true;
                else alterations.add("alter table " + q(t.name) + " alter column " + q(f.name())
                        + (want.otherwise() == null ? " drop default" : " set default " + want.otherwise()));
            }
            if (modify) alterations.add("alter table " + q(t.name) + " modify column " + definition(t, want));
            boolean unchecked = uncheckedRenames.contains(f.name());
            if (unchecked && had.constants().equals(want.constants())) alterations.add("alter table " + q(t.name) + " add " + check(t.name, want));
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
                    if (!had.constants().isEmpty() && !unchecked) alterations.add(dropCheck(t.name, present));
                    renames.forEach((before, after) -> alterations.add("update " + q(t.name) + " set " + q(f.name()) + " = " + literal(after)
                            + " where " + q(f.name()) + " = " + literal(before)));
                    if (!want.constants().isEmpty()) alterations.add("alter table " + q(t.name) + " add " + check(t.name, want));
                }
            }
        }

        // what Summer made and the class no longer has
        if (old != null) {
            for (Column had : old.columns.values()) {
                if (t.columns.containsKey(had.name()) || renamedColumns.containsValue(had.name()) || !columns.contains(had.name())) continue;
                if (drop && t.owned) {
                    if (sqlite) rebuild = true;
                    else last.add("alter table " + q(t.name) + " drop column " + q(had.name()));
                } else {
                    // kept, but an insert that does not name it must still work
                    if (had.notNull()) {
                        if (sqlite) rebuild = true;
                        else if (mysql) alterations.add("alter table " + q(t.name) + " modify column "
                                + definition(t, new Column(had.name(), had.type(), false, had.otherwise(), had.constants(), true)));
                        else alterations.add("alter table " + q(t.name) + " alter column " + q(had.name()) + " drop not null");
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
            for (Key k : had.values()) if (!k.equals(t.keys.get(k.name()))) first.add(dropKey(t.name, k.name()));
        }
        for (Index i : before.values()) {
            if (i.equals(t.indexes.get(i.name()))) continue;
            first.add(mysql ? "drop index " + (mariadb ? "if exists " : "") + q(i.name()) + " on " + q(t.name) : "drop index if exists " + q(i.name()));
        }
        List<String> indexes = new ArrayList<>();
        for (Index i : t.indexes.values()) if (!i.equals(before.get(i.name()))) indexes.add(createIndex(t.name, i));

        if (old != null && !had.equals(t.keys)) {
            if (sqlite) {
                rebuild = true;
            } else {
                for (Key k : t.keys.values()) if (!k.equals(had.get(k.name()))) constraints.add("alter table " + q(t.name) + " add " + foreign(k));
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
        rebuild(c, t, columns, renamedColumns, renamedConstants);
    }

    /** The name the table has now, before any statement of this run. */
    private String currentName(String name) {
        for (String s : first) {
            if (s.startsWith("alter table ") && s.endsWith(" rename to " + q(name))) return s.substring(13, s.indexOf('"', 13));
        }
        return name;
    }

    private static boolean widens(String from, String to) {
        if (from.startsWith("varchar(") && (to.equals("text") || to.equals("longtext"))) return true;
        if (from.startsWith("varchar(") && to.startsWith("varchar(")) return length(to) > length(from);
        return from.equals("smallint") && (to.equals("integer") || to.equals("bigint")) || from.equals("integer") && to.equals("bigint");
    }

    private static int length(String type) { return Integer.parseInt(type.substring(type.indexOf('(') + 1, type.indexOf(')'))); }

    /** SQLite alters very little: a new table, the rows copied over, the old one dropped. */
    private void rebuild(Connection c, Table t, Set<String> columns, Map<String, String> renamedColumns,
                         Map<String, Map<String, String>> renamedConstants) throws SQLException {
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
                if (drop && t.owned) continue;
                made.columns.put(name, new Column(name, r.getString("type"), false, r.getString("dflt_value"), List.of(), true));
            }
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
        first.add(create(made, next));
        first.add("insert into " + q(next) + " (" + String.join(", ", into) + ") select " + String.join(", ", from) + " from " + q(t.name));
        first.add("drop table " + q(t.name));
        first.add("alter table " + q(next) + " rename to " + q(t.name));
        t.indexes.values().forEach(i -> last.add(createIndex(t.name, i)));
    }

    // ---- change files

    private List<Path> files() {
        if (!Files.isDirectory(changeFiles)) return List.of();
        try (Stream<Path> all = Files.list(changeFiles)) {
            return all.filter(p -> p.getFileName().toString().endsWith(".sql")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Splits a script at the semicolons that are not inside quotes, comments or {@code $$}. */
    static List<String> statements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int i = 0;
        while (i < script.length()) {
            char c = script.charAt(i);
            int end = -1;
            if (c == '\'' || c == '"' || c == '`') {
                end = script.indexOf(c, i + 1);
                end = end < 0 ? script.length() : end + 1;
            } else if (script.startsWith("--", i)) {
                end = script.indexOf('\n', i);
                i = end < 0 ? script.length() : end;
                continue;
            } else if (script.startsWith("/*", i)) {
                end = script.indexOf("*/", i + 2);
                i = end < 0 ? script.length() : end + 2;
                continue;
            } else if (c == '$' && NamedSql.dollarQuoted(script, i) > 0) {
                end = NamedSql.dollarQuoted(script, i);
            }
            if (end >= 0) {
                current.append(script, i, end);
                i = end;
            } else if (c == ';') {
                if (!current.toString().isBlank()) out.add(current.toString().strip());
                current.setLength(0);
                i++;
            } else {
                current.append(c);
                i++;
            }
        }
        if (!current.toString().isBlank()) out.add(current.toString().strip());
        return out;
    }
}
