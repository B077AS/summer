package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The limits of {@link MemoryLoginAttempts}, counted in a database for all instances together. Every count goes up with one
 * conditional update, so parallel guesses on different instances cannot pass a limit. Logins and addresses are stored
 * hashed.
 *
 * @see JdbcStores
 */
@Component
public class JdbcLoginAttempts implements LoginAttempts {
    private static final long PURGE_EVERY = 10 * 60_000L;

    private final Jdbc jdbc;
    private final int perPair;
    private final AtomicLong purged = new AtomicLong();

    public JdbcLoginAttempts(DataSource source, @Config("security.login.attempts") @Default("5") int perPair,
                             @Config("security.jdbc.create-tables") @Default("true") boolean create) {
        if (perPair < 1) throw new IllegalArgumentException("security.login.attempts is at least 1");
        this.jdbc = new Jdbc(source);
        this.perPair = perPair;
        if (create) {
            jdbc.create("summer_login_counts", "id VARCHAR(64) NOT NULL PRIMARY KEY, since BIGINT NOT NULL, attempts INT NOT NULL");
            jdbc.create("summer_devices", "login_id VARCHAR(64) NOT NULL, device VARCHAR(64) NOT NULL, expires BIGINT NOT NULL, "
                    + "PRIMARY KEY (login_id, device)");
        }
    }

    @Override public long attempt(String login, String address, String device) {
        return jdbc.with(connection -> {
            long now = System.currentTimeMillis();
            purge(connection, now);
            String[] keys;
            long[] limits;
            if (trusted(connection, login, device, now)) {
                keys = new String[]{hash("d:" + device + ' ' + login)};
                limits = new long[]{perPair};
            } else {
                // the address first: one that is locked out must not add a row for each login it makes up
                keys = new String[]{hash("a:" + address), hash("l:" + login), hash("p:" + address + ' ' + login)};
                limits = new long[]{perPair * 4L, perPair * 20L, perPair};
            }
            List<String> counted = new ArrayList<>();
            for (int i = 0; i < keys.length; i++) {
                long wait = count(connection, "summer_login_counts", keys[i], limits[i], now, MemoryLoginAttempts.WINDOW);
                if (wait > 0) {
                    for (String key : counted) uncount(connection, key);
                    return (wait + 999) / 1000;
                }
                counted.add(keys[i]);
            }
            return 0L;
        });
    }

    /** 0 when counted, else the milliseconds until there is room. */
    static long count(Connection connection, String table, String key, long limit, long now, long window) throws SQLException {
        long expired = now - window;
        for (int tries = 0; tries < 5; tries++) {
            if (Jdbc.update(connection, "UPDATE " + table + " SET attempts = attempts + 1 WHERE id = ? AND since > ? AND attempts < ?",
                    key, expired, limit) == 1) {
                return 0;
            }
            if (Jdbc.update(connection, "UPDATE " + table + " SET since = ?, attempts = 1 WHERE id = ? AND since <= ?",
                    now, key, expired) == 1) {
                return 0;
            }
            List<long[]> found = Jdbc.query(connection, "SELECT since, attempts FROM " + table + " WHERE id = ?",
                    rows -> new long[]{rows.getLong(1), rows.getLong(2)}, key);
            if (found.isEmpty()) {
                if (Jdbc.insert(connection, "INSERT INTO " + table + " (id, since, attempts) VALUES (?, ?, 1)", key, now)) return 0;
            } else if (found.getFirst()[0] > expired && found.getFirst()[1] >= limit) {
                return found.getFirst()[0] - expired;
            }
        }
        return 1000;   // the row keeps changing under us: that many guesses at once can wait
    }

    private static void uncount(Connection connection, String key) throws SQLException {
        Jdbc.update(connection, "UPDATE summer_login_counts SET attempts = attempts - 1 WHERE id = ? AND attempts > 0", key);
    }

    @Override public void succeeded(String login, String address, String device) {
        jdbc.change(connection -> {
            long now = System.currentTimeMillis();
            String clear = "DELETE FROM summer_login_counts WHERE id = ?";
            if (trusted(connection, login, device, now)) {
                Jdbc.update(connection, clear, hash("d:" + device + ' ' + login));
            } else {
                Jdbc.update(connection, clear, hash("p:" + address + ' ' + login));
                uncount(connection, hash("a:" + address));
                uncount(connection, hash("l:" + login));
            }
            if (device != null) remember(connection, hash(login), device, now + MemoryLoginAttempts.TRUSTED_FOR);
            return null;
        });
    }

    private static void remember(Connection connection, String login, String device, long expires) throws SQLException {
        String renew = "UPDATE summer_devices SET expires = ? WHERE login_id = ? AND device = ?";
        if (Jdbc.update(connection, renew, expires, login, device) == 0) {
            Jdbc.insert(connection, "INSERT INTO summer_devices (login_id, device, expires) VALUES (?, ?, ?)", login, device, expires);
        }
        List<String> known = Jdbc.query(connection, "SELECT device FROM summer_devices WHERE login_id = ? ORDER BY expires DESC",
                rows -> rows.getString(1), login);
        for (int i = MemoryLoginAttempts.DEVICES; i < known.size(); i++) {
            Jdbc.update(connection, "DELETE FROM summer_devices WHERE login_id = ? AND device = ?", login, known.get(i));
        }
    }

    private static boolean trusted(Connection connection, String login, String device, long now) throws SQLException {
        return device != null && !Jdbc.query(connection, "SELECT 1 FROM summer_devices WHERE login_id = ? AND device = ? AND expires > ?",
                rows -> 1, hash(login), device, now).isEmpty();
    }

    private void purge(Connection connection, long now) throws SQLException {
        long last = purged.get();
        if (now - last > PURGE_EVERY && purged.compareAndSet(last, now)) {
            Jdbc.update(connection, "DELETE FROM summer_login_counts WHERE since <= ?", now - MemoryLoginAttempts.WINDOW);
            Jdbc.update(connection, "DELETE FROM summer_devices WHERE expires <= ?", now);
        }
    }

    private static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
