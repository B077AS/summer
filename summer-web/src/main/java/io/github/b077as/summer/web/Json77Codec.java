package io.github.b077as.summer.web;

import io.github.b077as.json.Json77;
import io.github.b077as.json.JsonException;

import java.lang.reflect.Type;

final class Json77Codec implements JsonCodec {
    private final Json77 json;

    Json77Codec(Json77 json) {
        this.json = json;
    }

    @Override public byte[] write(Object value) { return json.writeBytes(value); }

    @Override public Object read(byte[] bytes, Type type) {
        try {
            Object value = json.read(bytes, type);
            if (value == null) throw new BadRequest("a JSON body is required");
            return value;
        } catch (JsonException e) {
            // the position helps the client; the message itself can name classes, so it stays here
            String where = e.path() != null ? " at " + e.path() : e.line() > 0 ? " at line " + e.line() + ", column " + e.column() : "";
            throw new BadRequest("invalid JSON body" + where);
        }
    }
}
