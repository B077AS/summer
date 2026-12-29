package io.github.b077as.summer.gson;

import com.google.gson.ExclusionStrategy;
import com.google.gson.FieldAttributes;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.annotations.SerializedName;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.web.BadRequest;
import io.github.b077as.summer.web.JsonCodec;
import io.github.b077as.summer.web.PasswordHolder;

import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.function.Function;

/**
 * {@code @Use(GsonCodec.class)} makes routes read and write JSON with Gson. The default is strict, and knows
 * {@code Optional}, {@code Instant}, {@code LocalDate} and {@code LocalDateTime}, which Gson alone does not. A {@code Gson}
 * component replaces it entirely. In a named module, open your packages to {@code com.google.gson}.
 */
@Component
@SuppressWarnings("exports")     // the library is an optional dependency: whoever uses this class requires it
public class GsonCodec implements JsonCodec {
    private final Gson gson;

    public GsonCodec(Optional<Gson> gson) {
        HidesHash hides = new HidesHash();
        this.gson = gson.orElseGet(GsonCodec::standard).newBuilder().addSerializationExclusionStrategy(hides).registerTypeAdapterFactory(hides).create();
    }

    /** An application's own Gson keeps password hashes to itself too. */
    private static final class HidesHash implements ExclusionStrategy, TypeAdapterFactory {
        /** The superclasses of every {@link PasswordHolder} seen: a field is asked about by the class that declares it. */
        private final Set<Class<?>> holders = ConcurrentHashMap.newKeySet();

        @Override public boolean shouldSkipField(FieldAttributes field) {
            return field.getName().equals("passwordHash") && (PasswordHolder.class.isAssignableFrom(field.getDeclaringClass())
                    || holders.contains(field.getDeclaringClass()));
        }

        /** Makes nothing: Gson asks here first, before it looks at the fields of the type. */
        @Override public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
            if (PasswordHolder.class.isAssignableFrom(type.getRawType())) {
                for (Class<?> c = type.getRawType().getSuperclass(); c != null; c = c.getSuperclass()) holders.add(c);
            }
            return null;
        }

        @Override public boolean shouldSkipClass(Class<?> type) { return false; }
    }

    private static Gson standard() {
        return new GsonBuilder().setStrictness(Strictness.STRICT).disableHtmlEscaping()
                .registerTypeAdapterFactory(new Optionals())
                .registerTypeAdapterFactory(new MissingOptionals())
                .registerTypeAdapter(Instant.class, text(Instant::parse))
                .registerTypeAdapter(LocalDate.class, text(LocalDate::parse))
                .registerTypeAdapter(LocalDateTime.class, text(LocalDateTime::parse))
                .create();
    }

    private static <T> TypeAdapter<T> text(Function<String, T> parse) {
        return new TypeAdapter<T>() {
            @Override public void write(JsonWriter out, T value) throws IOException { out.value(value.toString()); }

            @Override public T read(JsonReader in) throws IOException { return parse.apply(in.nextString()); }
        }.nullSafe();
    }

    /** A null field is an empty {@code Optional}; an empty one is left out. */
    private static final class Optionals implements TypeAdapterFactory {
        @SuppressWarnings("unchecked")
        @Override public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
            if (type.getRawType() != Optional.class) return null;
            Type of = type.getType() instanceof ParameterizedType p ? p.getActualTypeArguments()[0] : Object.class;
            TypeAdapter<Object> inner = (TypeAdapter<Object>) gson.getAdapter(TypeToken.get(of));
            TypeAdapter<Optional<Object>> adapter = new TypeAdapter<>() {
                @Override public void write(JsonWriter out, Optional<Object> value) throws IOException {
                    if (value == null || value.isEmpty()) out.nullValue();
                    else inner.write(out, value.get());
                }

                @Override public Optional<Object> read(JsonReader in) throws IOException {
                    if (in.peek() != JsonToken.NULL) return Optional.ofNullable(inner.read(in));
                    in.nextNull();
                    return Optional.empty();
                }
            };
            return (TypeAdapter<T>) adapter;
        }
    }

    /**
     * An {@code Optional} of a record that is not in the JSON is empty. Gson would hand null to the constructor. In a class
     * it stays what the class says, as with the other libraries.
     */
    private static final class MissingOptionals implements TypeAdapterFactory {
        @Override public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
            if (!type.getRawType().isRecord()) return null;
            List<List<String>> optionals = new ArrayList<>();     // of each, all the names it can have
            for (RecordComponent part : type.getRawType().getRecordComponents()) {
                if (part.getType() == Optional.class) optionals.add(names(gson, type.getRawType(), part));
            }
            if (optionals.isEmpty()) return null;
            TypeAdapter<T> record = gson.getDelegateAdapter(this, type);
            TypeAdapter<JsonElement> trees = gson.getAdapter(JsonElement.class);
            return new TypeAdapter<>() {
                @Override public void write(JsonWriter out, T value) throws IOException { record.write(out, value); }

                @Override public T read(JsonReader in) throws IOException {
                    JsonElement tree = trees.read(in);
                    if (tree instanceof JsonObject object) {
                        for (List<String> names : optionals) {
                            if (names.stream().noneMatch(object::has)) object.add(names.getFirst(), JsonNull.INSTANCE);
                        }
                    }
                    // as text: read from the tree, a number too large for its field would be cut to fit, and 1.5 would be 1
                    return record.fromJson(tree.toString());
                }
            };
        }

        private static List<String> names(Gson gson, Class<?> record, RecordComponent part) {
            try {
                Field field = record.getDeclaredField(part.getName());
                SerializedName own = field.getAnnotation(SerializedName.class);
                if (own == null) return List.of(gson.fieldNamingStrategy().translateName(field));
                List<String> names = new ArrayList<>(List.of(own.value()));
                names.addAll(List.of(own.alternate()));
                return names;
            } catch (NoSuchFieldException e) {
                throw new IllegalStateException(e);     // a record has a field for each component
            }
        }
    }

    /** Gson lets the last of two equal keys win, which two readers of one document can disagree on. */
    private static void refuseDuplicateKeys(String text) throws IOException {
        JsonReader in = new JsonReader(new StringReader(text));
        in.setStrictness(Strictness.STRICT);
        Deque<Set<String>> objects = new ArrayDeque<>();
        while (true) {
            switch (in.peek()) {
                case BEGIN_OBJECT -> { in.beginObject(); objects.push(new HashSet<>()); }
                case END_OBJECT -> { in.endObject(); objects.pop(); }
                case BEGIN_ARRAY -> in.beginArray();
                case END_ARRAY -> in.endArray();
                case NAME -> { if (!objects.element().add(in.nextName())) throw new BadRequest("invalid JSON body: a key appears twice"); }
                case END_DOCUMENT -> { return; }
                default -> in.skipValue();
            }
        }
    }

    @Override public byte[] write(Object value) { return gson.toJson(value).getBytes(StandardCharsets.UTF_8); }

    @Override public Parts open(String json) {
        JsonElement tree;
        try {
            refuseDuplicateKeys(json);
            JsonReader in = new JsonReader(new StringReader(json));
            in.setStrictness(Strictness.STRICT);
            tree = gson.fromJson(in, JsonElement.class);
            if (in.peek() != JsonToken.END_DOCUMENT) throw new BadRequest("invalid JSON");
        } catch (IOException | JsonParseException | IllegalStateException | NumberFormatException e) {
            throw new BadRequest("invalid JSON");
        }
        if (tree == null || !tree.isJsonObject()) throw new BadRequest("a JSON object is required");
        return (key, type) -> {
            JsonElement part = tree.getAsJsonObject().get(key);
            if (part == null || part.isJsonNull()) return null;
            try {
                return gson.fromJson(part, TypeToken.get(type));
            } catch (JsonParseException | IllegalStateException | NumberFormatException | UnsupportedOperationException
                    | java.time.DateTimeException e) {
                throw new BadRequest("invalid " + key);
            } catch (RuntimeException e) {
                throw refused(e, "invalid " + key);
            }
        };
    }

    /**
     * What to throw for a value the constructor of a record did not take. Gson wraps that in a plain RuntimeException, whose
     * message quotes the values and so must not reach a log either.
     */
    private static RuntimeException refused(RuntimeException e, String detail) {
        return e.getClass() == RuntimeException.class ? new BadRequest(detail) : e;
    }

    @Override public Object read(byte[] json, Type type) {
        Object value;
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(json)).toString();
            refuseDuplicateKeys(text);
            JsonReader in = new JsonReader(new StringReader(text));
            in.setStrictness(Strictness.STRICT);
            value = gson.fromJson(in, TypeToken.get(type));
            if (value != null && in.peek() != JsonToken.END_DOCUMENT) throw new BadRequest("invalid JSON body");
        } catch (CharacterCodingException e) {
            throw new BadRequest("the body is not UTF-8");
        } catch (IOException | JsonParseException | IllegalStateException | NumberFormatException | java.time.DateTimeException e) {
            throw new BadRequest("invalid JSON body");
        } catch (RuntimeException e) {
            throw refused(e, "invalid JSON body");
        }
        if (value == null) throw new BadRequest("a JSON body is required");
        return value;
    }
}
