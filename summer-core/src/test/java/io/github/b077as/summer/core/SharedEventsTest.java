package io.github.b077as.summer.core;

import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The queue, the table and its cleaning, when the database is not always there. */
class SharedEventsTest {
    private static final long MILLI = 1_000_000;

    /** H2 in memory, which can be switched off. */
    private static final class Source implements DataSource {
        final String url = "jdbc:h2:mem:c" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        volatile boolean down;
        /** Breaks the connection after what it was asked to write is written. */
        volatile boolean breaks;

        @Override public Connection getConnection() throws SQLException {
            if (down) throw new SQLException("the database is down");
            Connection real = DriverManager.getConnection(url);
            if (!breaks) return real;
            real.setAutoCommit(true);
            return (Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (_, method, args) -> {
                Object result = method.invoke(real, args);
                if (!(result instanceof PreparedStatement statement)) return result;
                return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {PreparedStatement.class}, (_, asked, values) -> {
                    Object answer = asked.invoke(statement, values);
                    if (asked.getName().equals("executeUpdate") && breaks) {
                        breaks = false;
                        throw new SQLException("the connection broke");
                    }
                    return answer;
                });
            });
        }

        long count() throws SQLException {
            try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement(); ResultSet rows = s.executeQuery("SELECT COUNT(*) FROM summer_events")) {
                rows.next();
                return rows.getLong(1);
            }
        }

        void run(String sql) throws SQLException {
            try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
                s.execute(sql);
            }
        }

        @Override public Connection getConnection(String user, String password) throws SQLException { return getConnection(); }
        @Override public PrintWriter getLogWriter() { return null; }
        @Override public void setLogWriter(PrintWriter out) { }
        @Override public void setLoginTimeout(int seconds) { }
        @Override public int getLoginTimeout() { return 0; }
        @Override public Logger getParentLogger() { return null; }
        @Override public <T> T unwrap(Class<T> type) throws SQLException { throw new SQLException("no"); }
        @Override public boolean isWrapperFor(Class<?> type) { return false; }
    }

    private static SharedEvents server(Source source, long keepMillis, long staleMillis) {
        return new DatabaseEvents(source, Duration.ofMillis(10), true, keepMillis * MILLI, 50 * MILLI, staleMillis * MILLI);
    }

    private static LinkedBlockingQueue<String> hear(SharedEvents server) {
        var heard = new LinkedBlockingQueue<String>();
        server.start((name, text) -> heard.add(name + " " + text));
        return heard;
    }

    private static String next(LinkedBlockingQueue<String> heard) throws InterruptedException { return heard.poll(15, TimeUnit.SECONDS); }

    @Test void aDatabaseThatComesBackGetsWhatWaited() throws Exception {
        Source source = new Source();
        try (SharedEvents a = server(source, 60_000, 60_000); SharedEvents b = server(source, 60_000, 60_000)) {
            hear(a);
            var heard = hear(b);
            source.down = true;
            for (int i = 0; i < 20; i++) a.send("n", "" + i);
            Thread.sleep(400);
            assertNull(heard.poll());
            source.down = false;
            for (int i = 0; i < 20; i++) assertEquals("n " + i, next(heard));
        }
    }

    @Test void whatWaitedTooLongIsNotSent() throws Exception {
        Source source = new Source();
        try (SharedEvents a = server(source, 60_000, 300); SharedEvents b = server(source, 60_000, 300)) {
            hear(a);
            var heard = hear(b);
            source.down = true;
            a.send("n", "old");
            Thread.sleep(2500);
            source.down = false;
            a.send("n", "new");
            assertEquals("n new", next(heard));
        }
    }

    @Test void writtenTwiceIsHeardOnce() throws Exception {
        Source source = new Source();
        try (SharedEvents a = server(source, 60_000, 60_000); SharedEvents b = server(source, 60_000, 60_000)) {
            var heard = hear(b);
            source.breaks = true;
            hear(a);
            a.send("n", "1");
            assertEquals("n 1", next(heard));
            a.send("n", "2");
            assertEquals("n 2", next(heard));
            Thread.sleep(300);
            assertNull(heard.poll());
            assertEquals(3, source.count(), "it was written twice");
        }
    }

    @Test void thereIsAnEndToWhatWaits() throws Exception {
        Source source = new Source();
        Metrics metrics = new Metrics();
        SharedEvents a = server(source, 60_000, 60_000);
        a.measure(metrics);
        source.down = true;
        for (int i = 0; i < 10_050; i++) a.send("n", "x");      // nothing writes yet
        source.down = false;
        try (SharedEvents b = server(source, 60_000, 60_000)) {
            var heard = hear(b);
            hear(a);
            a.close();
            for (int i = 0; i < 10_000; i++) assertEquals("n x", next(heard));
            Thread.sleep(100);
            assertNull(heard.poll());
            a.send("n", "after the end");
        }
        long start = System.nanoTime();
        SharedEvents c = server(source, 60_000, 60_000);
        hear(c);
        source.down = true;
        c.send("n", "never");
        c.close();
        assertTrue(System.nanoTime() - start < 8_000 * MILLI, "a database that is down does not keep it from closing");
    }

    @Test void whatEverybodyHasReadIsDeleted() throws Exception {
        Source source = new Source();
        try (SharedEvents a = server(source, 400, 60_000); SharedEvents b = server(source, 400, 60_000)) {
            hear(a);
            var heard = hear(b);
            a.send("n", "1");
            assertEquals("n 1", next(heard));
            assertEquals(1, source.count(), "kept for a while");
            long end = System.nanoTime() + 10_000 * MILLI;
            while (source.count() > 0 && System.nanoTime() < end) Thread.sleep(20);
            assertEquals(0, source.count());
            a.send("n", "2");
            assertEquals("n 2", next(heard));
        }
    }

    @Test void aTableThatWasEmptiedIsFollowedAgain() throws Exception {
        Source source = new Source();
        try (SharedEvents a = server(source, 60_000, 60_000); SharedEvents b = server(source, 60_000, 60_000)) {
            hear(a);
            var heard = hear(b);
            for (int i = 0; i < 100; i++) a.send("n", "" + i);
            for (int i = 0; i < 100; i++) assertEquals("n " + i, next(heard));
            source.run("TRUNCATE TABLE summer_events RESTART IDENTITY");
            a.send("n", "lost");
            Thread.sleep(500);
            heard.clear();
            a.send("n", "again");
            assertEquals("n again", next(heard));
        }
    }

    @Test void halfACharacterDoesNotSpoilTheOthers() throws Exception {
        Source source = new Source();
        try (SharedEvents a = server(source, 60_000, 60_000); SharedEvents b = server(source, 60_000, 60_000)) {
            hear(a);
            var heard = hear(b);
            a.send("n", "\ud83d x \ude00 \0 \ud83d\ude00");
            assertEquals("n ? x ? ? \ud83d\ude00", next(heard));
        }
        assertThrows(IllegalArgumentException.class, () -> SharedEvents.checked("n", "x".repeat(SharedEvents.MAX_LENGTH + 1)));
    }

    @Test void aListenerThatIsBusyDoesNotHoldUpWhoPublishes() throws Exception {
        Source source = new Source();
        try (SharedEvents a = server(source, 60_000, 60_000); SharedEvents b = server(source, 60_000, 60_000)) {
            hear(a);
            var heard = new LinkedBlockingQueue<String>();
            b.start((_, text) -> {
                if (text.equals("0")) {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        heard.add("interrupted");
                    }
                }
                heard.add(text);
            });
            long start = System.nanoTime();
            for (int i = 0; i < 1000; i++) a.send("n", "" + i);
            assertTrue(System.nanoTime() - start < 400 * MILLI);
            for (int i = 0; i < 1000; i++) assertEquals("" + i, next(heard));
        }
    }
}
