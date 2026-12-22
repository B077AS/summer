package io.github.b077as.summer.security;

import io.github.b077as.json.Json77;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A user returned from a route must not take its password hash along. */
class UserJsonTest {
    public record Account(String id, String passwordHash) implements User { }

    public static final class Person implements User {
        public String getPasswordHash() { return "top-secret"; }

        @Override public String passwordHash() { return "top-secret"; }

        @Override public String id() { return "p"; }

        public final String name = "Ann";
    }

    interface Staff extends User { }

    interface Lead extends Staff { }

    public record Admin(String id, String passwordHash) implements Lead { }

    @Test void theHashIsNeverWritten() {
        assertFalse(Json77.builder().build().write(new Admin("root", "top-secret")).contains("top-secret"));
        Json77 json = Json77.builder().build();
        String record = json.write(new Account("ann", "top-secret"));
        assertTrue(record.contains("ann"), record);
        assertFalse(record.contains("top-secret"), record);
        String bean = json.write(new Person());
        assertFalse(bean.contains("top-secret"), bean);
    }
}
