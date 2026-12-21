package io.github.b077as.summer.web;

import io.github.b077as.json.Json77;
import io.github.b077as.json.JsonException;

import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

final class Json77Codec implements JsonCodec {
    private final Json77 json;

    Json77Codec(Json77 json) {
        this.json = json;
    }

    @Override public byte[] write(Object value) { return json.writeBytes(value); }

    private static String utf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();   // malformed input is reported
        } catch (CharacterCodingException e) {
            throw new BadRequest("the body is not UTF-8");
        }
    }

    @Override public Object read(byte[] bytes, Type type) {
        try {
            // not read(bytes): that makes json77 set up a stream decoder with its own 8 KB buffer for every request
            Object value = json.bind(json.parse(utf8(bytes)), type);
            if (value == null) throw new BadRequest("a JSON body is required");
            return value;
        } catch (JsonException e) {
            // the position helps the client; the message itself can name classes, so it stays here
            String where = e.path() != null ? " at " + e.path() : e.line() > 0 ? " at line " + e.line() + ", column " + e.column() : "";
            throw new BadRequest("invalid JSON body" + where);
        }
    }
}
