package io.github.b077as.summer.jackson;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.web.BadRequest;
import io.github.b077as.summer.web.JsonCodec;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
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
    private final ObjectMapper mapper;

    public JacksonCodec(Optional<ObjectMapper> mapper) {
        this.mapper = mapper.orElseGet(() -> JsonMapper.builder(JsonFactory.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).build());
    }

    @Override public byte[] write(Object value) { return mapper.writeValueAsBytes(value); }

    @Override public Object read(byte[] json, Type type) {
        Object value;
        try {
            value = mapper.readValue(json, mapper.constructType(type));
        } catch (JacksonException e) {
            // the message can name classes and quote input, so only the position goes to the client
            var at = e.getLocation();
            throw new BadRequest("invalid JSON body" + (at == null ? "" : " at line " + at.getLineNr() + ", column " + at.getColumnNr()));
        }
        if (value == null) throw new BadRequest("a JSON body is required");
        return value;
    }
}
