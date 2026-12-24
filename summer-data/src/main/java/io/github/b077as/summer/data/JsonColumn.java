package io.github.b077as.summer.data;

import io.github.b077as.json.Json77;
import io.github.b077as.json.JsonException;
import io.github.b077as.json.TypeRef;

import java.lang.reflect.Type;

/** For generated code: a {@link Json} column. The only class here that needs json77, which the application brings. */
public final class JsonColumn<T> implements ColumnType<T, Model.JsonText> {
    private static final Json77 JSON = Json77.builder().build();

    private final Type type;

    public JsonColumn(Type type) { this.type = type; }

    public static Type type(Class<?> raw, Type... arguments) { return arguments.length == 0 ? raw : TypeRef.of(raw, arguments).type(); }

    @Override public Model.JsonText write(T value) { return new Model.JsonText(JSON.write(value)); }

    @SuppressWarnings("unchecked")
    @Override public T read(Model.JsonText column) {
        try {
            return (T) JSON.bind(JSON.parse(column.text()), type);
        } catch (JsonException e) {
            // its message can quote the text
            throw new DataException("a JSON column is not a " + type.getTypeName() + (e.path() == null ? "" : " at " + e.path()));
        }
    }
}
