package io.github.b077as.summer.jackson;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.web.BadRequest;
import io.github.b077as.summer.web.JsonCodec;
import io.github.b077as.summer.web.PasswordHolder;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Type;
import java.util.Optional;

/**
 * {@code @Use(JacksonCodec.class)} makes routes read and write JSON with Jackson. Provide an {@code ObjectMapper}
 * component to configure it; the default also refuses duplicate keys. In a named module, open your packages to
 * {@code tools.jackson.databind}.
 */
@Component
@SuppressWarnings("exports")     // the library is an optional dependency: whoever uses this class requires it
public class JacksonCodec implements JsonCodec {
    /** An application's own mapper keeps password hashes to itself too: in a record, behind a getter or in a public field. */
    @JsonIgnoreProperties(value = "passwordHash", allowSetters = true)
    private interface HidesHash {
        @JsonIgnore String passwordHash();

        @JsonIgnore String getPasswordHash();
    }

    private final ObjectMapper mapper;

    public JacksonCodec(Optional<ObjectMapper> mapper) {
        ObjectMapper chosen = mapper.orElseGet(() -> JsonMapper.builder(JsonFactory.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build());
        this.mapper = chosen.rebuild().addMixIn(PasswordHolder.class, HidesHash.class).build();
    }

    @Override public byte[] write(Object value) { return mapper.writeValueAsBytes(value); }

    @Override public Parts open(String json) {
        JsonNode tree;
        try {
            tree = mapper.readTree(json);
        } catch (JacksonException e) {
            throw new BadRequest("invalid JSON" + where(e));
        }
        if (tree == null || !tree.isObject()) throw new BadRequest("a JSON object is required");
        return (key, type) -> {
            JsonNode part = tree.get(key);
            if (part == null || part.isNull()) return null;
            try {
                return mapper.treeToValue(part, mapper.constructType(type));
            } catch (JacksonException e) {
                throw new BadRequest("invalid " + key);
            }
        };
    }

    /** The message can name classes and quote input, so only the position goes to the client. */
    private static String where(JacksonException e) {
        var at = e.getLocation();
        return at == null ? "" : " at line " + at.getLineNr() + ", column " + at.getColumnNr();
    }

    @Override public Object read(byte[] json, Type type) {
        Object value;
        try {
            value = mapper.readValue(json, mapper.constructType(type));
        } catch (JacksonException e) {
            throw new BadRequest("invalid JSON body" + where(e));
        }
        if (value == null) throw new BadRequest("a JSON body is required");
        return value;
    }
}
