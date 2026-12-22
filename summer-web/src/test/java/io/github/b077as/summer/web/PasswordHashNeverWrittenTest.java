package io.github.b077as.summer.web;

import com.google.gson.Gson;
import io.github.b077as.summer.gson.GsonCodec;
import io.github.b077as.summer.jackson.JacksonCodec;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Neither codec writes a password hash, with its own mapper or with the application's. */
class PasswordHashNeverWrittenTest {
    public interface Staff extends PasswordHolder { }

    public record Account(String id, String passwordHash) implements Staff { }

    @Test void byJacksonOrGson() {
        for (JsonCodec codec : List.of(new JacksonCodec(Optional.empty()), new JacksonCodec(Optional.of(JsonMapper.builder().build())),
                new GsonCodec(Optional.empty()), new GsonCodec(Optional.of(new Gson())))) {
            String written = new String(codec.write(List.of(new Account("ann", "top-secret"))), StandardCharsets.UTF_8);
            assertTrue(written.contains("ann"), written);
            assertFalse(written.contains("top-secret"), codec.getClass().getSimpleName() + " " + written);
        }
    }
}
