package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.Db;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Changes to tables that an application is using: they do not wait long for a lock, and PostgreSQL builds indexes beside the writing. */
class LiveTablesTest {
    private static final String MAIN = "@App @Use(Database.class) public class Main { }";
    private static final String NAMED = "@Table(\"lt_things\") public record Thing(@Id long id, String name) { }";
    private static final String TITLED = "@Table(\"lt_things\") public record Thing(@Id long id, String name, @Nullable String title) { }";
    private static final String INDEXED = "@Table(\"lt_things\") @Index(\"name\") public record Thing(@Id long id, String name) { }";
    private static final String UNIQUE = "@Table(\"lt_things\") public record Thing(@Id long id, @Unique String name) { }";

    @TempDir Path dir;
    private String url;

    @AfterEach void clear() throws SQLException {
        if (url != null) drop();
    }

    private void on(String kind) throws SQLException {
        url = TestDb.server(kind);
        Assumptions.assumeTrue(url != null, "no " + kind + " given");
        drop();
    }

    private void drop() throws SQLException {
        for (String t : List.of("lt_things", "summer_schema", "summer_changes")) sql("drop table if exists " + t);
    }

    private void sql(String... statements) throws SQLException {
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            for (String statement : statements) s.execute(statement);
        }
    }

    private long count(String query) throws SQLException {
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement(); ResultSet r = s.executeQuery(query)) {
            r.next();
            return r.getLong(1);
        }
    }

    /** PostgreSQL: 1 if the index is there and in use, 0 if there is none, -1 for what a failed build left. */
    private int index(String name) throws SQLException {
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("select i.indisvalid from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = '" + name + "'")) {
            return !r.next() ? 0 : r.getBoolean(1) ? 1 : -1;
        }
    }

    private Compile app(String thing) throws Exception {
        String data = "import io.github.b077as.summer.data.*; ";
        return new Compile(dir.resolve("c" + System.nanoTime())).sources("t", data + MAIN, data + thing).expectSuccess();
    }

    private Container start(Compile c, String... more) throws Exception {
        var app = c.app("t.MainWiring").property("db.url", url).property("db.schema", "apply")
                .property("db.pending", dir.resolve("pending.sql").toString()).property("db.changes", dir.resolve("changes").toString());
        for (int i = 0; i < more.length; i += 2) app.property(more[i], more[i + 1]);
        return app.start();
    }

    private String refused(Compile c, String... more) {
        StringBuilder all = new StringBuilder();
        for (Throwable e = assertThrows(Exception.class, () -> start(c, more).close()); e != null; e = e.getCause()) all.append(e.getMessage()).append('\n');
        return all.toString();
    }

    private void file(String name, String sql) throws IOException {
        Files.createDirectories(dir.resolve("changes"));
        Files.writeString(dir.resolve("changes").resolve(name), sql);
    }

    private void things(String... names) throws Exception {
        start(app(NAMED)).close();
        for (int i = 0; i < names.length; i++) sql("insert into lt_things (id, name) values (" + (i + 1) + ", '" + names[i] + "')");
    }

    /** A transaction that has read the table and stays open: no other can alter it until it ends. */
    private Connection reading() throws SQLException {
        Connection c = DriverManager.getConnection(url);
        c.setAutoCommit(false);
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select count(*) from lt_things")) {
            r.next();
        }
        return c;
    }

    @ParameterizedTest @ValueSource(strings = {"postgres", "mysql", "mariadb"})
    void aLockThatIsLetGoIsWaitedFor(String kind) throws Exception {
        on(kind);
        things("a");
        Compile titled = app(TITLED);
        try (Connection open = reading()) {
            Thread other = Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(2500);
                    open.commit();
                } catch (InterruptedException | SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            long before = System.nanoTime();
            try (Container app = start(titled, "db.schema-lock-timeout", "1s")) {
                assertEquals(0, app.get(Db.class).sql("select count(title) from lt_things").one(Long.class));
            }
            assertTrue(System.nanoTime() - before > 2_000_000_000L, "it did not have to wait");
            other.join();
        }
    }

    @ParameterizedTest @ValueSource(strings = {"postgres", "mysql", "mariadb"})
    void aLockThatStaysStopsTheStart(String kind) throws Exception {
        on(kind);
        things("a");
        Compile titled = app(TITLED);
        try (Connection open = reading()) {
            String said = refused(titled, "db.schema-lock-timeout", "200ms");
            assertTrue(said.contains("db.schema-lock-timeout") && said.contains("10 tries"), said);
            open.commit();
        }
        assertEquals(0, count("select count(*) from information_schema.columns where table_name = 'lt_things' and column_name = 'title'"));
        start(titled).close();
    }

    @Test void aChangeFileBuildsAnIndexBesideTheWriting() throws Exception {
        on("postgres");
        things("a");
        file("0001-index.sql", """
                insert into lt_things (id, name) values (10, 'b');
                create index concurrently lt_by_name on lt_things (name);
                insert into lt_things (id, name) values (11, 'c');
                """);
        Compile c = app(NAMED);
        start(c).close();
        start(c).close();
        assertEquals(1, index("lt_by_name"));
        assertEquals(3, count("select count(*) from lt_things"));
        assertEquals(1, count("select count(*) from summer_changes where stopped is null"));
    }

    @Test void aBuildThatFailsCanBeStartedAgain() throws Exception {
        on("postgres");
        things("same", "same");
        file("0001-index.sql", """
                insert into lt_things (id, name) values (10, 'b');
                create unique index concurrently lt_one_name on lt_things (name);
                insert into lt_things (id, name) values (11, 'c');
                """);
        Compile c = app(TITLED);
        String said = refused(c);
        assertTrue(said.contains("statement 2 of 3") && said.contains("has to be unique") && said.contains("what has run is not run again"), said);
        assertEquals(0, index("lt_one_name"), "what the build left is gone, or it would go on refusing rows");
        assertEquals(3, count("select count(*) from lt_things"));
        assertEquals(0, count("select count(title) from lt_things"), "the column was committed before the build");

        sql("delete from lt_things where id = 2");
        start(c).close();
        assertEquals(1, index("lt_one_name"));
        assertEquals(3, count("select count(*) from lt_things"), "the first statement did not run a second time");
        start(c).close();
    }

    /** An index of that name is there: PostgreSQL may have finished what a killed start had asked for, or the name is taken. */
    @Test void aNameThatIsTakenIsNotTakenForDone() throws Exception {
        on("postgres");
        things("a");
        sql("create index lt_taken on lt_things (id)");
        file("0001-index.sql", "create index concurrently lt_taken on lt_things (name);\n");
        Compile c = app(NAMED);
        refused(c);
        String said = refused(c);
        assertTrue(said.contains("lt_taken") && said.contains("if not exists"), said);
        // nothing of the statement has run, so it may be changed
        file("0001-index.sql", "create index concurrently if not exists lt_taken on lt_things (name);\n");
        start(c).close();
        assertEquals(1, count("select count(*) from summer_changes where stopped is null"));
    }

    @ParameterizedTest @ValueSource(strings = {"postgres", "mysql", "mariadb"})
    void aStatementOfAFileWaitsAndTriesAgainToo(String kind) throws Exception {
        on(kind);
        things("a");
        file("0001-note.sql", "insert into lt_things (id, name) values (2, 'b');\nalter table lt_things add column note varchar(20);\n");
        Compile c = app(NAMED);
        try (Connection open = reading()) {
            Thread other = Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(2500);
                    open.commit();
                } catch (InterruptedException | SQLException e) {
                    throw new IllegalStateException(e);
                }
            });
            try (Container app = start(c, "db.schema-lock-timeout", "1s")) {
                assertEquals(0, app.get(Db.class).sql("select count(note) from lt_things").one(Long.class));
            }
            other.join();
        }
        assertEquals(2, count("select count(*) from lt_things"), "the row is there once");
    }

    @Test void aBuildNeedsAName() throws Exception {
        on("postgres");
        things("a");
        file("0001-index.sql", "create index concurrently on lt_things (name);\n");
        String said = refused(app(NAMED));
        assertTrue(said.contains("give the index a name"), said);
    }

    @Test void anIndexOfAnEntityIsBuiltBesideTheWriting() throws Exception {
        on("postgres");
        things("a", "b");
        Compile indexed = app(INDEXED);
        refused(indexed, "db.schema", "check");
        String script = Files.readString(dir.resolve("pending.sql"));
        assertTrue(script.contains("commit;\ncreate index concurrently if not exists \"ix_lt_things_name\""), script);
        start(indexed).close();
        assertEquals(1, index("ix_lt_things_name"));
        start(indexed, "db.schema", "check").close();
    }

    @Test void uniqueOverRepeatedValuesStopsTheStartAndLeavesNoIndex() throws Exception {
        on("postgres");
        things("same", "same");
        Compile unique = app(UNIQUE);
        String said = refused(unique);
        assertTrue(said.contains("has to be unique"), said);
        assertEquals(0, index("uq_lt_things_name"));
        sql("delete from lt_things where id = 2");
        start(unique).close();
        assertEquals(1, index("uq_lt_things_name"));
    }

    @Test void whatAnEarlierBuildLeftIsBuiltAnew() throws Exception {
        on("postgres");
        things("same", "same");
        assertThrows(SQLException.class, () -> sql("create unique index concurrently uq_lt_things_name on lt_things (name)"));
        assertEquals(-1, index("uq_lt_things_name"));
        sql("delete from lt_things where id = 2");
        start(app(UNIQUE)).close();
        assertEquals(1, index("uq_lt_things_name"));
    }
}
