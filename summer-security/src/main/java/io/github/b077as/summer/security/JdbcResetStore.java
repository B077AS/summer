package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;

import javax.sql.DataSource;
import java.util.Optional;

/**
 * Resets under way, in the application's database, so that any instance can finish one.
 *
 * @see JdbcStores
 */
@Component
public class JdbcResetStore implements ResetStore {
    private final Jdbc jdbc;

    public JdbcResetStore(DataSource source, @Config("security.jdbc.create-tables") @Default("true") boolean create) {
        this.jdbc = new Jdbc(source);
        if (create) {
            jdbc.create("summer_resets", "user_id VARCHAR(255) NOT NULL PRIMARY KEY, token VARCHAR(64) NOT NULL, expires BIGINT NOT NULL",
                    "token", "expires");
        }
    }

    @Override public void put(String userId, String hash, long expires) {
        jdbc.change(connection -> {
            Jdbc.update(connection, "DELETE FROM summer_resets WHERE expires <= ?", System.currentTimeMillis());
            // changed in place: MySQL deadlocks where two delete and insert one key
            if (Jdbc.update(connection, "UPDATE summer_resets SET token = ?, expires = ? WHERE user_id = ?", hash, expires, userId) == 1) return true;
            // two requests at once: whichever row is there is a valid one
            return Jdbc.insert(connection, "INSERT INTO summer_resets (user_id, token, expires) VALUES (?, ?, ?)", userId, hash, expires);
        });
    }

    @Override public Optional<String> find(String hash, long now) {
        return jdbc.read(connection -> Jdbc.query(connection, "SELECT user_id FROM summer_resets WHERE token = ? AND expires > ?",
                rows -> rows.getString(1), hash, now).stream().findFirst());
    }

    @Override public boolean take(String hash) {
        return jdbc.with(connection -> Jdbc.update(connection, "DELETE FROM summer_resets WHERE token = ?", hash) == 1);
    }
}
