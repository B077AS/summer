package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sessions in a database that every instance shares, so that a login, a logout and a changed user count on all of them.
 * Each authenticated request is one query by primary key: give it a pooled {@link DataSource}.
 *
 * @see JdbcStores
 */
@Component
public class JdbcSessionStore implements SessionStore {
    private static final long PURGE_EVERY = 10 * 60_000L;

    private final Jdbc jdbc;
    private final long longest;
    private final int perUser;
    private final AtomicLong purged = new AtomicLong();

    public JdbcSessionStore(DataSource source, @Config("security.session.lifetime") @Default("12h") Duration lifetime,
                            @Config("security.session.remember") @Default("30d") Duration remember,
                            @Config("security.session.max-per-user") @Default("50") int perUser,
                            @Config("security.jdbc.create-tables") @Default("true") boolean create) {
        this.jdbc = new Jdbc(source);
        this.longest = Math.max(lifetime.toMillis(), remember.toMillis());
        if (perUser < 1) throw new IllegalArgumentException("security.session.max-per-user is at least 1");
        this.perUser = perUser;
        if (create) {
            jdbc.create("summer_sessions", "id VARCHAR(64) NOT NULL PRIMARY KEY, user_id VARCHAR(255) NOT NULL, "
                    + "created BIGINT NOT NULL, used BIGINT NOT NULL, remembered INT NOT NULL", "user_id");
            jdbc.create("summer_user_versions", "user_id VARCHAR(255) NOT NULL PRIMARY KEY, version BIGINT NOT NULL");
        }
    }

    @Override public void put(String key, Session session) {
        jdbc.change(connection -> {
            Jdbc.update(connection, "INSERT INTO summer_sessions (id, user_id, created, used, remembered) VALUES (?, ?, ?, ?, ?)",
                    key, session.userId(), session.created(), session.used(), session.remembered() ? 1 : 0);
            List<String> keys = Jdbc.query(connection, "SELECT id FROM summer_sessions WHERE user_id = ? AND id <> ? ORDER BY used DESC",
                    rows -> rows.getString(1), session.userId(), key);
            for (int i = perUser - 1; i < keys.size(); i++) {
                Jdbc.update(connection, "DELETE FROM summer_sessions WHERE id = ?", keys.get(i));
            }
            long now = System.currentTimeMillis();
            long last = purged.get();
            if (now - last > PURGE_EVERY && purged.compareAndSet(last, now)) {
                Jdbc.update(connection, "DELETE FROM summer_sessions WHERE created < ?", now - longest);
            }
            return null;
        });
    }

    @Override public Session get(String key) {
        return jdbc.read(connection -> Jdbc.query(connection, "SELECT s.user_id, s.created, s.used, v.version, s.remembered FROM summer_sessions s "
                        + "LEFT JOIN summer_user_versions v ON v.user_id = s.user_id WHERE s.id = ?",
                rows -> new Session(rows.getString(1), rows.getLong(2), rows.getLong(3), rows.getLong(4), rows.getInt(5) == 1), key)
                .stream().findFirst().orElse(null));
    }

    @Override public void touch(String key, long used) {
        jdbc.change(connection -> Jdbc.update(connection, "UPDATE summer_sessions SET used = ? WHERE id = ?", used, key));
    }

    @Override public void remove(String key) {
        jdbc.change(connection -> Jdbc.update(connection, "DELETE FROM summer_sessions WHERE id = ?", key));
    }

    @Override public void removeAll(String userId) {
        jdbc.change(connection -> Jdbc.update(connection, "DELETE FROM summer_sessions WHERE user_id = ?", userId));
    }

    @Override public Map<String, Session> list(String userId) {
        return jdbc.read(connection -> {
            Map<String, Session> own = new HashMap<>();
            Jdbc.query(connection, "SELECT id, created, used, remembered FROM summer_sessions WHERE user_id = ?", rows -> own.put(
                    rows.getString(1), new Session(userId, rows.getLong(2), rows.getLong(3), 0, rows.getInt(4) == 1)), userId);
            return own;
        });
    }

    @Override public void clear() {
        jdbc.change(connection -> Jdbc.update(connection, "DELETE FROM summer_sessions"));
    }

    @Override public void changed(String userId) {
        jdbc.change(connection -> {
            String bump = "UPDATE summer_user_versions SET version = version + 1 WHERE user_id = ?";
            if (Jdbc.update(connection, bump, userId) == 0
                    && !Jdbc.insert(connection, "INSERT INTO summer_user_versions (user_id, version) VALUES (?, 1)", userId)) {
                Jdbc.update(connection, bump, userId);
            }
            return null;
        });
    }
}
