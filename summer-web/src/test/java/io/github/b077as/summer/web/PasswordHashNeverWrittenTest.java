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

    /** Keeps the hash where a record does not: in a class above it, in a public field, behind a getter. */
    public static class Row {
        public String id = "ann";
        public String passwordHash = "top-secret";
    }

    public static class Person extends Row implements Staff {
        @Override public String passwordHash() { return passwordHash; }
    }

    public static class Bean implements Staff {
        private final String hash = "ann";
        private final String passwordHash = "top-secret";

        public String getHash() { return hash; }

        public String getPasswordHash() { return passwordHash; }

        @Override public String passwordHash() { return passwordHash; }
    }

    @Test void byJacksonOrGson() {
        for (JsonCodec codec : List.of(new JacksonCodec(Optional.empty()), new JacksonCodec(Optional.of(JsonMapper.builder().build())),
                new GsonCodec(Optional.empty()), new GsonCodec(Optional.of(new Gson())))) {
            for (Staff one : List.of(new Account("ann", "top-secret"), new Person(), new Bean())) {
                String written = new String(codec.write(List.of(one)), StandardCharsets.UTF_8);
                assertTrue(written.contains("ann"), written);
                assertFalse(written.contains("top-secret"), codec.getClass().getSimpleName() + " " + written);
            }
        }
    }
}
