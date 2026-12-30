package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Wiring;
import io.github.b077as.summer.data.Db;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The application's own SQL files: each runs once, and what became of it is known, whatever goes wrong. */
class ChangeFilesTest {
    private static final String MAIN = "@App @Use(Database.class) public class Main { }";
    private static final String NAMED = "@Table(\"cf_things\") public record Thing(@Id long id, String name) { }";
    private static final String TITLED = "@Table(\"cf_things\") public record Thing(@Id long id, String name, @Nullable String title) { }";
    @TempDir Path dir;

    private Compile app(String thing) throws Exception {
        String data = "import io.github.b077as.summer.data.*; ";
        return new Compile(dir.resolve("c" + System.nanoTime())).sources("t", data + MAIN, data + thing).expectSuccess();
    }

    private String url(String kind) throws SQLException {
        // lower case as Summer has it, for the tables a test makes before the application starts
        if (kind.equals("h2")) return "jdbc:h2:mem:c" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE";
        if (kind.equals("sqlite")) return "jdbc:sqlite:" + dir.resolve(System.nanoTime() + ".db");
        String real = TestDb.server(kind);
        Assumptions.assumeTrue(real != null, "no " + kind + " given");
        try (Connection c = DriverManager.getConnection(real); Statement s = c.createStatement()) {
            for (String t : List.of("cf_things", "cf_extra", "summer_schema", "summer_changes")) s.execute("drop table if exists " + t);
        }
        return real;
    }

    private Container start(Compile c, String url, String... more) throws Exception {
        var app = c.app("t.MainWiring").property("db.url", url).property("db.schema", "apply")
                .property("db.pending", dir.resolve("pending.sql").toString()).property("db.changes", dir.resolve("changes").toString());
        for (int i = 0; i < more.length; i += 2) app.property(more[i], more[i + 1]);
        return app.start();
    }

    private void file(String name, String sql) throws IOException {
        Files.createDirectories(dir.resolve("changes"));
        Files.writeString(dir.resolve("changes").resolve(name), sql);
    }

    private String refused(Compile c, String url, String... more) {
        StringBuilder all = new StringBuilder();
        for (Throwable e = assertThrows(Exception.class, () -> start(c, url, more).close()); e != null; e = e.getCause()) all.append(e.getMessage()).append('\n');
        return all.toString();
    }

    private static long count(Container app, String sql) { return app.get(Db.class).sql(sql).one(Long.class); }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aFileForOldDataIsSkippedOnANewDatabase(String kind) throws Exception {
        String url = url(kind);
        file("0001-titles.sql", "-- only for existing data\nupdate cf_things set title = old_name;\n");
        file("0002-seed.sql", "insert into cf_things (id, name) values (1, 'first');\n");
        Compile c = app(TITLED);
        for (int i = 0; i < 2; i++) {
            try (Container app = start(c, url)) {
                assertEquals(1, count(app, "select count(*) from cf_things"));
                assertEquals(2, count(app, "select count(*) from summer_changes"));
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aFileForOldDataRunsOnADatabaseThatHasThem(String kind) throws Exception {
        String url = url(kind);
        try (Container app = start(app(NAMED), url)) {
            app.get(Db.class).sql("insert into cf_things (id, name) values (1, 'a')").update();
        }
        file("0001-titles.sql", "-- only for existing data\nupdate cf_things set title = name;\n");
        try (Container app = start(app(TITLED), url)) {
            assertEquals(1, count(app, "select count(*) from cf_things where title = 'a'"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void anEditedFileIsRefused(String kind) throws Exception {
        String url = url(kind);
        Compile c = app(NAMED);
        file("0001-seed.sql", "insert into cf_things (id, name) values (1, 'a  b');\n");
        start(c, url).close();
        // comments, empty lines, indentation and the line endings of another system are no change
        file("0001-seed.sql", "-- the first one\r\n\r\ninsert into cf_things (id, name)\r\n    values (1, 'a  b');\r\n");
        start(c, url).close();
        file("0001-seed.sql", "insert into cf_things (id, name) values (1, 'a b');\n");
        String why = refused(c, url);
        assertTrue(why.contains("0001-seed.sql") && why.contains("changed"), why);
        file("0001-seed.sql", "insert into cf_things (id, name) values (1, 'a  b'); delete from cf_things;\n");
        why = refused(c, url);
        assertTrue(why.contains("0001-seed.sql") && why.contains("changed"), why);
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aRenamedFileDoesNotRunAgain(String kind) throws Exception {
        String url = url(kind);
        Compile c = app(NAMED);
        file("0001-seed.sql", "insert into cf_things (id, name) select coalesce(max(id), 0) + 1, 'a' from cf_things;\n");
        start(c, url).close();
        Files.move(dir.resolve("changes/0001-seed.sql"), dir.resolve("changes/0001-first-row.sql"));
        for (int i = 0; i < 2; i++) {
            try (Container app = start(c, url)) {
                assertEquals(1, count(app, "select count(*) from cf_things"));
                assertEquals(1, count(app, "select count(*) from summer_changes where name = '0001-first-row.sql'"));
                assertEquals(1, count(app, "select count(*) from summer_changes"));
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aFileThatStoppedHalfwayGoesOn(String kind) throws Exception {
        String url = url(kind);
        Compile c = app(NAMED);
        String start = "create table cf_extra (id int primary key);\ninsert into cf_extra (id) values (1);\n"
                + "alter table cf_extra add column note varchar(10);\ninsert into cf_extra (id) values (2);\n";
        file("0001-extra.sql", start + "insert into cf_extra (id) values (2);\n");
        String why = refused(c, url);
        assertTrue(why.contains("0001-extra.sql, statement 5 of 5"), why);
        file("0001-extra.sql", start + "insert into cf_extra (id) values (3);\n");
        for (int i = 0; i < 2; i++) {
            try (Container app = start(c, url)) {
                assertEquals(3, count(app, "select count(*) from cf_extra"));
                assertEquals(1, count(app, "select count(*) from summer_changes"));
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "mysql", "mariadb"})
    void whatRanOfAStoppedFileMayNotChange(String kind) throws Exception {
        String url = url(kind);
        Compile c = app(NAMED);
        file("0001-extra.sql", "create table cf_extra (id int primary key);\ninsert into cf_extra (nonsense) values (1);\n");
        refused(c, url);
        file("0001-extra.sql", "create table cf_extra (id bigint primary key);\ninsert into cf_extra (id) values (1);\n");
        String why = refused(c, url);
        assertTrue(why.contains("0001-extra.sql") && why.contains("changed"), why);
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void whatEditorsAddIsNoPartOfAStatement(String kind) throws Exception {
        String url = url(kind);
        file("0001-marks.sql", "\uFEFFinsert into cf_things (id, name) values (1, 'a');\nupdate cf_things set name = 'b'/* why */where id = 1;\n");
        try (Container app = start(app(NAMED), url)) {
            assertEquals(1, count(app, "select count(*) from cf_things where name = 'b'"));
        }
    }

    /** What failed on a new database can still be marked, also where the tables are made by then. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aFileThatFailedOnANewDatabaseCanStillBeSkipped(String kind) throws Exception {
        String url = url(kind);
        Compile c = app(TITLED);
        file("0001-titles.sql", "update cf_things set title = old_name;\n");
        String why = refused(c, url);
        assertTrue(why.contains("0001-titles.sql, statement 1 of 1") && why.contains("-- only for existing data"), why);
        file("0001-titles.sql", "-- only for existing data\nupdate cf_things set title = old_name;\n");
        for (int i = 0; i < 2; i++) {
            try (Container app = start(c, url)) {
                assertEquals(1, count(app, "select count(*) from summer_changes"));
            }
        }
    }

    /** A first start that failed, and a second with nothing left to do, is the end of the database being new. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aDatabaseDoesNotStayNew(String kind) throws Exception {
        String url = url(kind);
        Compile c = app(TITLED);
        file("0001-bad.sql", "update cf_things set nonsense = 1;\n");
        refused(c, url);
        Files.delete(dir.resolve("changes/0001-bad.sql"));
        try (Container app = start(c, url)) {
            app.get(Db.class).sql("insert into cf_things (id, name) values (1, 'a')").update();
        }
        file("0002-titles.sql", "-- only for existing data\nupdate cf_things set title = name;\n");
        try (Container app = start(c, url)) {
            assertEquals(1, count(app, "select count(*) from cf_things where title = 'a'"));
        }
    }

    /** What is left for whoever runs the statements by hand. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void whatCheckWritesIsWhatApplyWouldRun(String kind) throws Exception {
        String url = url(kind);
        try (Container app = start(app(NAMED), url)) {
            app.get(Db.class).sql("insert into cf_things (id, name) values (1, 'it''s')").update();
        }
        file("0001-titles.sql", "update cf_things set title = name;\n");
        Compile two = app(TITLED);
        refused(two, url, "db.schema", "check");
        try (Connection db = DriverManager.getConnection(url); Statement s = db.createStatement()) {
            if (kind.equals("mysql") || kind.equals("mariadb")) s.execute("set session sql_mode = concat(@@sql_mode, ',ANSI_QUOTES,NO_BACKSLASH_ESCAPES')");
            String script = Files.readString(dir.resolve("pending.sql")).lines().filter(l -> !l.startsWith("--") && !l.startsWith("set session ")
                    && !l.equals("begin;") && !l.equals("commit;") && !l.startsWith("pragma ")).collect(java.util.stream.Collectors.joining("\n"));
            for (String sql : script.split(";\n")) if (!sql.isBlank()) s.execute(sql.endsWith(";") ? sql.substring(0, sql.length() - 1) : sql);
        }
        try (Container app = start(two, url, "db.schema", "check")) {
            assertEquals(1, count(app, "select count(*) from cf_things where title = 'it''s'"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"sqlite", "postgres"})
    void filesRunInTheSameOrderOnEverySystem(String kind) throws Exception {
        String url = url(kind);
        file("0001-b.sql", "insert into cf_things (id, name) values (1, 'small');\n");
        file("0001-C.sql", "insert into cf_things (id, name) values (1, 'capital') on conflict do nothing;\n");
        // capitals come first, so 0001-C runs, and 0001-b finds the key taken
        String why = refused(app(NAMED), url);
        assertTrue(why.contains("0001-b.sql"), why);
    }

    /** The semicolons inside a trigger are its own. */
    @ParameterizedTest @ValueSource(strings = {"sqlite", "mysql", "mariadb"})
    void aTriggerIsOneStatement(String kind) throws Exception {
        String url = url(kind);
        String trigger = kind.equals("sqlite")
                ? "create trigger cf_upper after insert on cf_things begin\n  update cf_things set name = case when new.id > 0 then upper(name) else name end where id = new.id;\nend;\n"
                : "create trigger cf_upper before insert on cf_things for each row begin\n  if new.id > 0 then\n    set new.name = case when 1 = 1 then upper(new.name) end;\n  end if;\nend;\n";
        file("0001-trigger.sql", trigger + "insert into cf_things (id, name) values (1, 'a');\n");
        // MySQL lets only an administrator make triggers while it keeps a binary log: the URL has to name one
        try (Container app = start(app(NAMED), url)) {
            assertEquals("A", app.get(Db.class).sql("select name from cf_things").one(String.class));
        }
    }

    /** A record of an earlier version has only the names. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void anOlderRecordIsTakenOver(String kind) throws Exception {
        String url = url(kind);
        Compile c = app(NAMED);
        try (Connection db = DriverManager.getConnection(url); Statement s = db.createStatement()) {
            s.execute("create table summer_changes (name varchar(200) primary key)");
            s.execute("insert into summer_changes (name) values ('0001-old.sql')");
        }
        file("0001-old.sql", "insert into cf_things (nonsense) values (1);\n");
        file("0002-new.sql", "insert into cf_things (id, name) values (1, 'a');\n");
        for (int i = 0; i < 2; i++) {
            try (Container app = start(c, url)) {
                assertEquals(1, count(app, "select count(*) from cf_things"));
                assertEquals(2, count(app, "select count(*) from summer_changes"));
            }
        }
        file("0001-old.sql", "insert into cf_things (nonsense) values (2);\n");
        String why = refused(c, url);
        assertTrue(why.contains("0001-old.sql") && why.contains("changed"), why);
    }

    // ---- the files the application carries, in src/main/resources/db/changes

    private static final String SEED = "insert into cf_things (id, name) values (1, 'carried');\n";

    private Container startCarried(Compile c, String url) throws Exception {
        return c.app("t.MainWiring").property("db.url", url).property("db.schema", "apply")
                .property("db.pending", dir.resolve("pending.sql").toString()).start();
    }

    @Test void theFilesOfTheResourcesRun() throws Exception {
        Compile c = app(NAMED);
        c.resource("db/changes/0001-seed.sql", "\uFEFF" + SEED);
        c.resource("db/changes/0002-more.sql", "insert into cf_things (id, name) values (2, 'b');\r\n");
        c.resource("db/changes/notes.txt", "not a change");
        String url = url("h2");
        for (int i = 0; i < 2; i++) {
            try (Container app = startCarried(c, url)) {
                assertEquals(2, count(app, "select count(*) from cf_things"));
                assertEquals(2, count(app, "select count(*) from summer_changes"));
            }
        }
    }

    @Test void theFilesInsideAJarRun() throws Exception {
        Compile c = app(NAMED);
        c.resource("db/changes/0001-seed.sql", SEED);
        Path jar = dir.resolve("app.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar)); Stream<Path> all = Files.walk(c.out)) {
            for (Path file : all.skip(1).toList()) {
                // as Maven packs them: with an entry for each folder
                out.putNextEntry(new JarEntry(c.out.relativize(file).toString().replace('\\', '/') + (Files.isDirectory(file) ? "/" : "")));
                if (Files.isRegularFile(file)) Files.copy(file, out);
                out.closeEntry();
            }
        }
        try (var loader = new URLClassLoader(new URL[] {jar.toUri().toURL()}, getClass().getClassLoader())) {
            var wiring = (Wiring) loader.loadClass("t.MainWiring").getConstructor().newInstance();
            try (Container app = Summer.builder(wiring).environment(Map.of()).directory(dir.resolve("work"))
                    .property("db.url", url("h2")).property("db.schema", "apply").start()) {
                assertEquals(1, count(app, "select count(*) from cf_things where name = 'carried'"));
            }
        }
    }

    @Test void theFilesOfALibraryDoNotRun() throws Exception {
        Compile library = new Compile(dir.resolve("library"));
        library.resource("db/changes/0001-theirs.sql", "insert into cf_things (id, name) values (9, 'theirs');\n");
        Compile c = app(NAMED).library(library);
        try (Container app = startCarried(c, url("h2"))) {
            assertEquals(0, count(app, "select count(*) from cf_things"));
        }
    }

    @Test void twoPlacesThatDisagreeAreRefused() throws Exception {
        String place = "target/changes-" + System.nanoTime();      // relative: a folder, and the same path in the resources
        Path folder = Files.createDirectories(Path.of(place));
        Compile c = app(NAMED);
        c.resource(place + "/0001-seed.sql", SEED);
        String url = url("h2");
        Files.writeString(folder.resolve("0001-seed.sql"), SEED.replace("\n", "\r\n"));
        start(c, url, "db.changes", place).close();                 // the same files in both are one and the same
        Files.writeString(folder.resolve("0002-more.sql"), "insert into cf_things (id, name) values (2, 'b');\n");
        String said = refused(c, url, "db.changes", place);
        assertTrue(said.contains("keep them in one place"), said);
    }

}
