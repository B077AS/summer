package io.github.b077as.summer.data;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** For generated code: a table as the class describes it, and how objects of it are read and changed. */
public record Model<T>(Class<T> type, String table, String was, List<Field> fields, List<IndexOn> indexes, List<Relation> relations,
                       Db.Reader<T> reader, Function<T, Object[]> values, Change<T> set, Change<T> attach) {

    /** A column. {@code type} is one of the logical types the dialects know. */
    public record Field(String name, String type, int length, int precision, int scale, boolean nullable, boolean id,
                        boolean generated, String otherwise, String was, List<String> constants, Map<String, String> renamed,
                        Role role) { }

    public enum Role { PLAIN, CREATED, UPDATED, VERSION }

    public record IndexOn(List<String> columns, boolean unique) { }

    /** {@code columns} are of this table for one, of the target for many. */
    public record Relation(String name, boolean many, Class<?> target, List<String> columns, OnDelete onDelete) { }

    /** Returns the object with one value changed: the same object, or a new record. */
    @FunctionalInterface
    public interface Change<T> {
        T apply(T row, int index, Object value);
    }

    List<Integer> keys() {
        var out = new java.util.ArrayList<Integer>(1);
        for (int i = 0; i < fields.size(); i++) if (fields.get(i).id()) out.add(i);
        return out;
    }

    /** Named one by one: with {@code *}, a column that another version of the application adds breaks statements already prepared. */
    String columns() { return fields.stream().map(f -> '"' + f.name() + '"').collect(java.util.stream.Collectors.joining(", ")); }

    int column(String name) {
        for (int i = 0; i < fields.size(); i++) if (fields.get(i).name().equals(name)) return i;
        throw new DataException(table + " has no column " + name);
    }
}
