package io.github.b077as.summer.data;

import io.github.b077as.summer.core.Page;
import io.github.b077as.summer.core.PageRequest;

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

    private Model<T> model() { return db.model(type()); }

    private static String quoted(String name) { return '"' + name + '"'; }

    private String where(Model<T> m, Db.Sql[] into, Object[] values) {
        StringBuilder out = new StringBuilder();
        List<Integer> keys = m.keys();
        for (int k = 0; k < keys.size(); k++) {
            out.append(k == 0 ? "" : " and ").append(quoted(m.fields().get(keys.get(k)).name())).append(" = :k").append(k);
        }
        return out.toString();
    }

    private static Db.Sql keyed(Db.Sql sql, Object[] parts) {
        for (int k = 0; k < parts.length; k++) sql.bind("k" + k, parts[k]);
        return sql;
    }

    @Override public Optional<T> find(K key) {
        Model<T> m = model();
        Object[] parts = parts(key);
        return keyed(db.sql("select * from " + quoted(m.table()) + " where " + where(m, null, parts)), parts).find(type());
    }

    @Override public boolean delete(K key) {
        Model<T> m = model();
        Object[] parts = parts(key);
        return keyed(db.sql("delete from " + quoted(m.table()) + " where " + where(m, null, parts)), parts).update() > 0;
    }

    private String order(Model<T> m) {
        StringBuilder out = new StringBuilder(" order by ");
        for (int key : m.keys()) out.append(out.length() > 10 ? ", " : "").append(quoted(m.fields().get(key).name()));
        return out.toString();
    }

    @Override public List<T> all() {
        Model<T> m = model();
        return db.sql("select * from " + quoted(m.table()) + order(m)).list(type());
    }

    @Override public Page<T> all(PageRequest page) {
        Model<T> m = model();
        List<T> items = db.sql("select * from " + quoted(m.table()) + order(m) + " limit " + page.size() + " offset " + page.offset()).list(type());
        return new Page<>(items, page.number(), page.size(), count());
    }

    @Override public long count() { return db.sql("select count(*) from " + quoted(model().table())).one(Long.class); }

    private static boolean unset(Object value) { return value == null || value instanceof Number n && n.longValue() == 0; }

    private static Object now(String type) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return switch (type) {
            case "instant" -> now;
            case "offset" -> OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
            default -> LocalDateTime.ofInstant(now, java.time.ZoneId.systemDefault());
        };
    }

    @Override public T save(T row) {
        Model<T> m = model();
        Object[] values = m.values().apply(row);
        List<Integer> keys = m.keys();
        boolean generated = keys.size() == 1 && m.fields().get(keys.getFirst()).generated();
        boolean fresh = generated && unset(values[keys.getFirst()]);
        int version = -1;
        for (int i = 0; i < values.length; i++) {
            Model.Field f = m.fields().get(i);
            if (f.role() == Model.Role.VERSION) version = i;
            if (f.role() == Model.Role.UPDATED) row = m.set().apply(row, i, now(f.type()));
        }
        if (version >= 0 && unset(m.values().apply(row)[version])) fresh = true;
        if (!fresh) {
            T updated = update(m, row, version);
            if (updated != null) return updated;
        }
        return insert(m, row, version);
    }

    /** Null if there is no such row yet. */
    private T update(Model<T> m, T row, int version) {
        Object[] values = m.values().apply(row);
        StringBuilder set = new StringBuilder();
        List<Integer> changed = new ArrayList<>();
        for (int i = 0; i < values.length; i++) {
            Model.Field f = m.fields().get(i);
            if (f.id() || f.role() == Model.Role.CREATED) continue;
            set.append(changed.isEmpty() ? "" : ", ").append(quoted(f.name())).append(" = :c").append(i);
            changed.add(i);
        }
        List<Integer> keys = m.keys();
        Object[] parts = keys.stream().map(k -> values[k]).toArray();
        String where = where(m, null, parts);
        if (changed.isEmpty()) {
            return keyed(db.sql("select count(*) from " + quoted(m.table()) + " where " + where), parts).one(Long.class) > 0 ? row : null;
        }
        String guard = version < 0 ? "" : " and " + quoted(m.fields().get(version).name()) + " = :seen";
        Db.Sql sql = keyed(db.sql("update " + quoted(m.table()) + " set " + set + " where " + where + guard), parts);
        long seen = version < 0 ? 0 : ((Number) values[version]).longValue();
        for (int i : changed) sql.bind("c" + i, i == version ? seen + 1 : values[i]);
        if (version >= 0) sql.bind("seen", seen);
        if (sql.update() > 0) return version < 0 ? row : m.set().apply(row, version, seen + 1);
        if (version >= 0 && keyed(db.sql("select count(*) from " + quoted(m.table()) + " where " + where), parts).one(Long.class) > 0) {
            throw new DataException.Conflict(m.table() + ": the row was saved by someone else since it was read");
        }
        return null;
    }

    private T insert(Model<T> m, T row, int version) {
        List<Integer> keys = m.keys();
        boolean identity = false;
        for (int i = 0; i < m.fields().size(); i++) {
            Model.Field f = m.fields().get(i);
            Object value = m.values().apply(row)[i];
            if (f.role() == Model.Role.CREATED && value == null) row = m.set().apply(row, i, now(f.type()));
            if (f.role() == Model.Role.VERSION) row = m.set().apply(row, i, 1L);
            if (f.generated() && keys.size() == 1 && unset(value)) {
                if (f.type().equals("uuid")) row = m.set().apply(row, i, UUID.randomUUID());
                else identity = true;
            }
        }
        Object[] values = m.values().apply(row);
        StringBuilder names = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (identity && m.fields().get(i).id()) continue;
            String comma = names.isEmpty() ? "" : ", ";
            names.append(comma).append(quoted(m.fields().get(i).name()));
            marks.append(comma).append(":c").append(i);
        }
        String text = names.isEmpty() ? "insert into " + quoted(m.table()) + " default values"
                : "insert into " + quoted(m.table()) + " (" + names + ") values (" + marks + ")";
        Db.Sql sql = db.sql(text);
        for (int i = 0; i < values.length; i++) if (!(identity && m.fields().get(i).id())) sql.bind("c" + i, values[i]);
        if (identity) {
            int key = keys.getFirst();
            long made = sql.insertReturningKey(m.fields().get(key).name());
            return m.set().apply(row, key, made);
        }
        sql.update();
        return row;
    }
}
