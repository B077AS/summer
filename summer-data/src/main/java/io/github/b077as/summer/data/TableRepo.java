package io.github.b077as.summer.data;

import io.github.b077as.summer.core.Page;
import io.github.b077as.summer.core.PageRequest;

import java.lang.ref.WeakReference;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** For generated code: what every repository does. */
public abstract class TableRepo<T, K> implements Repo<T, K> {
    protected final Db db;

    protected TableRepo(Db db) { this.db = db; }

    /** The row's class. */
    protected abstract Class<T> type();

    /** The key's values in the order of the id fields. */
    protected abstract Object[] parts(K key);

    /** What a repository says to the database, put together once. */
    private record Statements<T>(Model<T> model, List<Integer> keys, int[] changed, int version, boolean generated, int[] managed, String find, String delete,
                                 String all, String count, String exists, String update, String insert, String insertKeyed) { }

    private volatile Statements<T> statements;

    private static String quoted(String name) { return '"' + name + '"'; }

    private Statements<T> statements() {
        Statements<T> known = statements;
        if (known != null) return known;
        Model<T> m = db.model(type());
        List<Integer> keys = m.keys();
        String table = quoted(m.table());
        StringBuilder where = new StringBuilder();
        StringBuilder order = new StringBuilder();
        for (int k = 0; k < keys.size(); k++) {
            String column = quoted(m.fields().get(keys.get(k)).name());
            where.append(k == 0 ? "" : " and ").append(column).append(" = :k").append(k);
            order.append(k == 0 ? "" : ", ").append(column);
        }
        StringBuilder set = new StringBuilder();
        List<Integer> changed = new ArrayList<>();
        int version = -1;
        boolean generated = keys.size() == 1 && m.fields().get(keys.getFirst()).generated();
        boolean counted = generated && !m.fields().get(keys.getFirst()).type().equals("uuid");
        for (int i = 0; i < m.fields().size(); i++) {
            Model.Field f = m.fields().get(i);
            if (f.role() == Model.Role.VERSION) version = i;
            if (f.id() || f.role() == Model.Role.CREATED) continue;
            set.append(changed.isEmpty() ? "" : ", ").append(quoted(f.name())).append(" = :c").append(i);
            changed.add(i);
        }
        String guard = version < 0 ? "" : " and " + quoted(m.fields().get(version).name()) + " = :seen";
        known = new Statements<>(m, keys, changed.stream().mapToInt(Integer::intValue).toArray(), version, generated, managed(m, generated),
                "select " + m.columns() + " from " + table + " where " + where,
                "delete from " + table + " where " + where,
                "select " + m.columns() + " from " + table + " order by " + order,
                "select count(*) from " + table,
                "select count(*) from " + table + " where " + where,
                changed.isEmpty() ? null : "update " + table + " set " + set + " where " + where + guard,
                insertText(m, false, db.mysql()),
                counted ? insertText(m, true, db.mysql()) : null);
        statements = known;
        return known;
    }

    /** The fields that saving sets. */
    private static int[] managed(Model<?> m, boolean generated) {
        return java.util.stream.IntStream.range(0, m.fields().size())
                .filter(i -> m.fields().get(i).id() ? generated : m.fields().get(i).role() != Model.Role.PLAIN).toArray();
    }

    private static String insertText(Model<?> m, boolean withoutKey, boolean mysql) {
        StringBuilder names = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        for (int i = 0; i < m.fields().size(); i++) {
            if (withoutKey && m.fields().get(i).id()) continue;
            String comma = names.isEmpty() ? "" : ", ";
            names.append(comma).append(quoted(m.fields().get(i).name()));
            marks.append(comma).append(":c").append(i);
        }
        return names.isEmpty() ? "insert into " + quoted(m.table()) + (mysql ? " () values ()" : " default values")
                : "insert into " + quoted(m.table()) + " (" + names + ") values (" + marks + ")";
    }

    private static Db.Sql keyed(Db.Sql sql, Object[] parts) {
        for (int k = 0; k < parts.length; k++) sql.bind("k" + k, parts[k]);
        return sql;
    }

    @Override public Optional<T> find(K key) {
        return keyed(db.sql(statements().find()), parts(key)).find(type());
    }

    @Override public boolean delete(K key) {
        return keyed(db.sql(statements().delete()), parts(key)).update() > 0;
    }

    @Override public List<T> all() {
        return db.sql(statements().all()).list(type());
    }

    @Override public Page<T> all(PageRequest page) {
        List<T> items = db.sql(statements().all() + " limit " + page.size() + " offset " + page.offset()).list(type());
        long total = !items.isEmpty() && items.size() < page.size() ? page.offset() + items.size() : count();
        return new Page<>(items, page.number(), page.size(), total);
    }

    @Override public long count() { return db.sql(statements().count()).one(Long.class); }

    private static boolean unset(Object value) { return value == null || value instanceof Number n && n.longValue() == 0; }

    private static Object now(String type) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return switch (type) {
            case "instant" -> now;
            case "offset" -> OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            default -> LocalDateTime.ofInstant(now, java.time.ZoneId.systemDefault());
        };
    }

    /**
     * If the row was not saved, or its transaction does not commit, an object that is changed in place gets back the id,
     * version and times it had: it can be corrected and saved again.
     */
    @Override public T save(T row) {
        Statements<T> st = statements();
        Object[] values = st.model().values().apply(row);
        Object[] before = new Object[st.managed().length];
        for (int i = 0; i < before.length; i++) before[i] = values[st.managed()[i]];
        T saved;
        try {
            saved = save(st, row, values);
        } catch (RuntimeException | Error e) {
            restore(st, row, before);
            throw e;
        }
        if (saved == row && before.length > 0 && Transaction.active()) {
            var weak = new WeakReference<>(row);        // a transaction that saves a million rows does not keep them
            Transaction.onRollback(() -> {
                T object = weak.get();
                if (object != null) restore(st, object, before);
            });
        }
        return saved;
    }

    /** For a record, whose changes are new records, this does nothing. */
    private static <T> void restore(Statements<T> st, T row, Object[] before) {
        for (int i = 0; i < before.length; i++) st.model().set().apply(row, st.managed()[i], before[i]);
    }

    /** SQLite takes any length. */
    private void fits(Model<T> m, Object[] values) {
        for (int i = 0; i < values.length; i++) {
            Model.Field f = m.fields().get(i);
            Object value = values[i] instanceof Optional<?> o ? o.orElse(null) : values[i];
            if (!f.type().equals("string") || !(value instanceof String s) || s.length() <= f.length()) continue;
            int length = s.codePointCount(0, s.length());
            if (length > f.length()) throw new DataException(m.table() + "." + f.name() + " holds " + f.length() + " characters, and this has " + length);
        }
    }

    private T save(Statements<T> st, T row, Object[] values) {
        Model<T> m = st.model();
        if (db.sqlite()) fits(m, values);
        boolean fresh = st.generated() && unset(values[st.keys().getFirst()]);
        boolean changed = false;
        for (int i = 0; i < values.length; i++) {
            Model.Field f = m.fields().get(i);
            if (f.role() != Model.Role.UPDATED) continue;
            row = m.set().apply(row, i, now(f.type()));
            changed = true;
        }
        if (changed) values = m.values().apply(row);
        if (st.version() >= 0 && unset(values[st.version()])) fresh = true;
        if (!fresh) {
            T updated = update(st, row, values);
            if (updated != null) return updated;
        }
        return insert(st, row, values);
    }

    /** Null if there is no such row yet. */
    private T update(Statements<T> st, T row, Object[] values) {
        Model<T> m = st.model();
        Object[] parts = new Object[st.keys().size()];
        for (int k = 0; k < parts.length; k++) parts[k] = values[st.keys().get(k)];
        if (st.update() == null) return keyed(db.sql(st.exists()), parts).one(Long.class) > 0 ? row : null;
        int version = st.version();
        Db.Sql sql = keyed(db.sql(st.update()), parts);
        long seen = version < 0 ? 0 : ((Number) values[version]).longValue();
        for (int i : st.changed()) sql.bind("c" + i, i == version ? seen + 1 : values[i]);
        if (version >= 0) sql.bind("seen", seen);
        if (sql.update() > 0) return version < 0 ? row : m.set().apply(row, version, seen + 1);
        if (version < 0) return null;
        // it has a version, so it was there: to insert it again would undo somebody's delete
        throw new DataException.Conflict(m.table() + (keyed(db.sql(st.exists()), parts).one(Long.class) > 0
                ? ": the row was saved by someone else since it was read" : ": the row was deleted since it was read"));
    }

    private T insert(Statements<T> st, T row, Object[] values) {
        Model<T> m = st.model();
        boolean identity = false;
        boolean changed = false;
        for (int i = 0; i < values.length; i++) {
            Model.Field f = m.fields().get(i);
            if (f.role() == Model.Role.CREATED && values[i] == null) {
                row = m.set().apply(row, i, now(f.type()));
                changed = true;
            }
            if (f.role() == Model.Role.VERSION) {
                row = m.set().apply(row, i, 1L);
                changed = true;
            }
            if (st.generated() && f.id() && unset(values[i])) {
                if (f.type().equals("uuid")) {
                    row = m.set().apply(row, i, UUID.randomUUID());
                    changed = true;
                } else {
                    identity = true;
                }
            }
        }
        if (changed) values = m.values().apply(row);
        Db.Sql sql = db.sql(identity ? st.insertKeyed() : st.insert());
        for (int i = 0; i < values.length; i++) if (!(identity && m.fields().get(i).id())) sql.bind("c" + i, values[i]);
        if (identity) {
            int key = st.keys().getFirst();
            long made = sql.insertReturningKey(m.fields().get(key).name());
            return m.set().apply(row, key, made);
        }
        sql.update();
        return row;
    }
}
