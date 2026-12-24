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
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** For generated code: what every repository does. */
public abstract class TableRepo<T, K> implements Repo<T, K> {
    protected final Db db;

    protected TableRepo(Db db) { this.db = db; }

    /** The row's class. */
    protected abstract Class<T> summerType();

    /** The key's values in the order of the id fields. */
    protected abstract Object[] summerParts(K key);

    /** What a repository says to the database, put together once. */
    private record Statements<T>(Model<T> model, List<Integer> keys, int[] changed, int version, boolean generated, boolean touches, int[] managed, String find, String delete,
                                 String all, String count, String exists, String update, String insert, String insertKeyed) { }

    private volatile Statements<T> statements;

    private static String quoted(String name) { return '"' + name + '"'; }

    private Statements<T> statements() {
        Statements<T> known = statements;
        if (known != null) return known;
        Model<T> m = db.model(summerType());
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
        known = new Statements<>(m, keys, changed.stream().mapToInt(Integer::intValue).toArray(), version, generated,
                m.fields().stream().anyMatch(f -> f.role() == Model.Role.UPDATED), managed(m, generated),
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
        return keyed(db.sql(statements().find()), summerParts(key)).find(summerType());
    }

    @Override public boolean delete(K key) {
        return keyed(db.sql(statements().delete()), summerParts(key)).update() > 0;
    }

    @Override public List<T> all() {
        return db.sql(statements().all()).list(summerType());
    }

    @Override public Page<T> all(PageRequest page) {
        List<T> items = db.sql(statements().all() + " limit " + page.size() + " offset " + page.offset()).list(summerType());
        long total = !items.isEmpty() && items.size() < page.size() ? page.offset() + items.size() : count();
        return new Page<>(items, page.number(), page.size(), total);
    }

    @Override public void each(Consumer<? super T> row) { summerEach(row); }

    /** For generated code: {@code each} declared again with {@link Load}. */
    protected final void summerEach(Consumer<? super T> row, String... load) { db.sql(statements().all()).each(summerType(), row, load); }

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
        T ready = touched(st, row, values);
        if (ready != row || st.touches()) values = st.model().values().apply(ready);
        if (!fresh(st, values)) {
            T updated = update(st, ready, values);
            if (updated != null) return updated;
        }
        return insert(st, ready, values);
    }

    /** Checked, and with the time of this change. */
    private T touched(Statements<T> st, T row, Object[] values) {
        Model<T> m = st.model();
        if (db.sqlite()) fits(m, values);
        for (int i = 0; i < values.length; i++) {
            Model.Field f = m.fields().get(i);
            if (f.role() == Model.Role.UPDATED) row = m.set().apply(row, i, now(f.type()));
        }
        return row;
    }

    /** Surely not in the table yet. */
    private static boolean fresh(Statements<?> st, Object[] values) {
        return st.generated() && unset(values[st.keys().getFirst()]) || st.version() >= 0 && unset(values[st.version()]);
    }

    /** Many at once. What it does to each is what {@link #save(Object)} does. */
    @Override public List<T> save(Collection<? extends T> rows) {
        if (rows.isEmpty()) return List.of();
        Statements<T> st = statements();
        List<T> out = new ArrayList<>(rows);
        List<Object[]> before = new ArrayList<>(out.size());
        List<Object[]> values = new ArrayList<>(out.size());
        for (T row : out) {
            Object[] now = st.model().values().apply(row);
            values.add(now);
            before.add(java.util.Arrays.stream(st.managed()).mapToObj(i -> now[i]).toArray());
        }
        List<WeakReference<T>> given = out.stream().map(row -> new WeakReference<T>(row)).toList();
        Runnable undo = () -> {
            for (int i = given.size() - 1; i >= 0; i--) {
                T row = given.get(i).get();
                if (row != null) restore(st, row, before.get(i));
            }
        };
        return Transaction.call(false, () -> {
            Transaction.onRollback(undo);
            try {
                if (repeated(st, out, values)) out.replaceAll(this::save);      // the second has to find what the first did
                else saveTogether(st, out, values);
            } catch (RuntimeException | Error e) {
                undo.run();
                throw e;
            }
            return out;
        });
    }

    private static <T> boolean repeated(Statements<T> st, List<T> rows, List<Object[]> values) {
        Set<Object> objects = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Object> keys = new HashSet<>();
        for (int i = 0; i < rows.size(); i++) {
            Object[] of = values.get(i);
            if (!objects.add(rows.get(i))) return true;
            boolean keyless = st.generated() && unset(of[st.keys().getFirst()]);
            if (!keyless && !keys.add(st.keys().stream().map(k -> of[k]).toList())) return true;
        }
        return false;
    }

    private enum Kind { UPDATE, INSERT, INSERT_COUNTED }

    private void saveTogether(Statements<T> st, List<T> rows, List<Object[]> values) {
        Model<T> m = st.model();
        boolean itself = m.relations().stream().anyMatch(r -> !r.many() && r.target() == m.type());
        List<Integer> maybe = new ArrayList<>();
        Kind[] kinds = new Kind[rows.size()];
        for (int i = 0; i < kinds.length; i++) {
            rows.set(i, touched(st, rows.get(i), values.get(i)));
            if (st.touches()) values.set(i, m.values().apply(rows.get(i)));
            if (fresh(st, values.get(i))) kinds[i] = kind(st, values.get(i));
            else maybe.add(i);
        }
        // an update says whether the row was there. Where that is too late, or costs a round trip each, or nothing can be updated: ask
        if (!maybe.isEmpty() && (st.update() == null || st.version() < 0 && (itself || db.batchesOneByOne()))) {
            java.util.BitSet present = db.present(m.table(), st.keys().stream().map(k -> m.fields().get(k).name()).toList(),
                    maybe.stream().map(i -> st.keys().stream().map(k -> values.get(i)[k]).toArray()).toList());
            for (int n = 0; n < maybe.size(); n++) if (!present.get(n)) kinds[maybe.get(n)] = kind(st, values.get(maybe.get(n)));
            if (st.update() == null) maybe.clear();
        }
        for (int i : maybe) if (kinds[i] == null) kinds[i] = Kind.UPDATE;
        if (itself) {       // a row can point to one before it
            for (int from = 0, to; from < kinds.length; from = to) {
                for (to = from + 1; to < kinds.length && kinds[to] == kinds[from]; ) to++;
                List<Integer> run = new ArrayList<>();
                for (int i = from; i < to; i++) run.add(i);
                send(st, rows, values, run, kinds[from]);
            }
            return;
        }
        for (Kind kind : Kind.values()) send(st, rows, values, java.util.stream.IntStream.range(0, kinds.length).filter(i -> kinds[i] == kind).boxed().toList(), kind);
    }

    private static Kind kind(Statements<?> st, Object[] values) {
        return st.insertKeyed() != null && unset(values[st.keys().getFirst()]) ? Kind.INSERT_COUNTED : Kind.INSERT;
    }

    /** Rows of one kind. Null is for those that are there and have nothing to change. */
    private void send(Statements<T> st, List<T> rows, List<Object[]> values, List<Integer> which, Kind kind) {
        if (which.isEmpty() || kind == null) return;
        Model<T> m = st.model();
        if (kind == Kind.UPDATE) {
            // always in one order, or two that save the same rows could wait for each other
            List<Integer> updates = new ArrayList<>(which);
            Map<Integer, String> keys = HashMap.newHashMap(which.size());
            for (int i : which) keys.put(i, st.keys().stream().map(k -> String.valueOf(values.get(i)[k])).toList().toString());
            updates.sort(java.util.Comparator.comparing(keys::get));
            int[] counts = db.updateAll(st.update(), updates.stream().map(i -> changes(st, values.get(i))).toList());
            List<Integer> missing = new ArrayList<>();
            for (int u = 0; u < counts.length; u++) {
                int i = updates.get(u);
                if (counts[u] < 0) throw new DataException("the driver does not say which rows it updated: leave its option for bulk statements off");
                if (counts[u] == 0) {
                    if (st.version() >= 0) throw conflict(st, values.get(i));
                    missing.add(i);
                } else if (st.version() >= 0) {
                    rows.set(i, m.set().apply(rows.get(i), st.version(), ((Number) values.get(i)[st.version()]).longValue() + 1));
                }
            }
            missing.sort(null);
            send(st, rows, values, missing, Kind.INSERT);
            return;
        }
        for (int i : which) {
            rows.set(i, made(st, rows.get(i), values.get(i)));
            values.set(i, m.values().apply(rows.get(i)));
        }
        long[] keys = insertTogether(st, values, which, kind == Kind.INSERT_COUNTED);
        if (kind == Kind.INSERT_COUNTED) {
            for (int n = 0; n < which.size(); n++) rows.set(which.get(n), m.set().apply(rows.get(which.get(n)), st.keys().getFirst(), keys[n]));
        }
    }

    private long[] insertTogether(Statements<T> st, List<Object[]> values, List<Integer> which, boolean withoutKey) {
        if (which.isEmpty()) return new long[0];
        Model<T> m = st.model();
        String key = withoutKey ? m.fields().get(st.keys().getFirst()).name() : null;
        List<String> names = new ArrayList<>();
        for (int c = 0; c < m.fields().size(); c++) if (!(withoutKey && m.fields().get(c).id())) names.add("c" + c);
        List<Map<String, Object>> bound = new ArrayList<>(which.size());
        for (int i : which) {
            Map<String, Object> row = HashMap.newHashMap(names.size());
            for (String name : names) row.put(name, values.get(i)[Integer.parseInt(name.substring(1))]);
            bound.add(row);
        }
        String text = withoutKey ? st.insertKeyed() : st.insert();
        if (!db.batchesOneByOne() || names.isEmpty()) return db.insertAll(text, bound, key);
        return db.insertTogether(text.substring(0, text.lastIndexOf(" values (")), names, bound, key);
    }

    private Map<String, Object> changes(Statements<T> st, Object[] values) {
        Map<String, Object> bound = HashMap.newHashMap(st.changed().length + 2);
        for (int k = 0; k < st.keys().size(); k++) bound.put("k" + k, values[st.keys().get(k)]);
        long seen = st.version() < 0 ? 0 : ((Number) values[st.version()]).longValue();
        for (int i : st.changed()) bound.put("c" + i, i == st.version() ? seen + 1 : values[i]);
        if (st.version() >= 0) bound.put("seen", seen);
        return bound;
    }

    /** It has a version, so it was there: to insert it again would undo somebody's delete. */
    private DataException conflict(Statements<T> st, Object[] values) {
        Object[] parts = st.keys().stream().map(k -> values[k]).toArray();
        return new DataException.Conflict(st.model().table() + (keyed(db.sql(st.exists()), parts).one(Long.class) > 0
                ? ": the row was saved by someone else since it was read" : ": the row was deleted since it was read"));
    }

    /** Null if there is no such row yet. */
    private T update(Statements<T> st, T row, Object[] values) {
        Model<T> m = st.model();
        Object[] parts = new Object[st.keys().size()];
        for (int k = 0; k < parts.length; k++) parts[k] = values[st.keys().get(k)];
        if (st.update() == null) return keyed(db.sql(st.exists()), parts).one(Long.class) > 0 ? row : null;
        int version = st.version();
        Db.Sql sql = db.sql(st.update());
        changes(st, values).forEach(sql::bind);
        if (sql.update() > 0) return version < 0 ? row : m.set().apply(row, version, ((Number) values[version]).longValue() + 1);
        if (version < 0) return null;
        throw conflict(st, values);
    }

    /** With what a new row is given: the time, the first version, and a UUID if that is its key. */
    private T made(Statements<T> st, T row, Object[] values) {
        Model<T> m = st.model();
        for (int i = 0; i < values.length; i++) {
            Model.Field f = m.fields().get(i);
            if (f.role() == Model.Role.CREATED && values[i] == null) row = m.set().apply(row, i, now(f.type()));
            if (f.role() == Model.Role.VERSION) row = m.set().apply(row, i, 1L);
            if (st.generated() && f.id() && f.type().equals("uuid") && unset(values[i])) row = m.set().apply(row, i, UUID.randomUUID());
        }
        return row;
    }

    private T insert(Statements<T> st, T given, Object[] before) {
        Model<T> m = st.model();
        T row = made(st, given, before);
        Object[] values = st.managed().length > 0 ? m.values().apply(row) : before;
        boolean identity = st.insertKeyed() != null && unset(values[st.keys().getFirst()]);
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
