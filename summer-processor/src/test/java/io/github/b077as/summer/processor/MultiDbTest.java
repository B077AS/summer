package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.DataException;
import io.github.b077as.summer.data.Db;
import io.github.b077as.summer.data.Pool;
import io.github.b077as.summer.data.Repo;
import io.github.b077as.summer.data.Transaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @Databases}: each database its own tables, repositories and {@code Db}. */
class MultiDbTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.data.*; ";

    private Compile compile(String... sources) throws Exception {
        String[] all = new String[sources.length];
        for (int i = 0; i < sources.length; i++) all[i] = IMPORTS + sources[i];
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all);
    }

    private static final String APP = "@App @Use(Database.class) @Databases(\"blog\") public class Main { }";
    private static final String NOTE = "@Table public record Note(@Id long id, String text) { }";
    private static final String POST = "@Table(db = \"blog\") public record Post(@Id long id, String title) { }";
    private static final String NOTES = "public interface Notes extends Repo<Note, Long> { }";
    private static final String POSTS = "public interface Posts extends Repo<Post, Long> { }";
    private static final String STORE = "@Component public class Store { public final Notes notes; public final Posts posts; "
            + "public final Db db; public final Db blog; "
            + "public Store(Notes notes, Posts posts, Db db, Db blog) { this.notes = notes; this.posts = posts; this.db = db; this.blog = blog; } }";

    private static Object field(Object store, String name) throws Exception { return store.getClass().getField(name).get(store); }

    private static String tables(Db db) {
        return String.join(",", db.sql("select table_name from information_schema.tables where table_schema = 'public' "
                + "and table_name not like 'summer%' order by 1").list(String.class));
    }

    private Container start(Compile c, String main, String blog) throws Exception {
        return c.app("t.MainWiring").property("db.url", main).property("db.schema", "apply")
                .property("db.blog.url", blog).property("db.blog.schema", "apply").start();
    }

    private static String memory(String name) { return "jdbc:h2:mem:" + name + System.nanoTime() + ";DB_CLOSE_DELAY=-1"; }

    /** It said that the work had failed, and had kept it. */
    @Test void ifTheDatabaseThatWasOnlyReadIsGoneNothingIsWritten() throws Exception {
        try (Pool one = Pool.of(memory("one"), "", "", 2); Pool two = Pool.of(memory("two"), "", "", 2)) {
            Db main = Db.of(one);
            Db other = Db.of(two);
            main.sql("create table t (x int)").update();
            assertThrows(DataException.class, () -> Transaction.run(() -> {
                main.sql("insert into t values (1)").update();
                other.sql("select 1").one(Long.class);
                try (var c = two.getConnection(); var s = c.createStatement()) {
                    s.execute("shutdown immediately");
                }
            }));
            assertEquals(0, main.sql("select count(*) from t").one(Long.class));
        }
    }

    @SuppressWarnings("unchecked")
    @Test void eachDatabaseHasItsOwnTablesAndRepositories() throws Exception {
        Compile c = compile(APP, NOTE, POST, NOTES, POSTS, STORE).expectSuccess();
        try (Container app = start(c, memory("main"), memory("blog"))) {
            Object store = app.get(c.type("t.Store"));
            Db main = (Db) field(store, "db");
            Db blog = (Db) field(store, "blog");
            assertEquals("note", tables(main));
            assertEquals("post", tables(blog));
            assertEquals(main, app.get(Db.class), "asked for by class, Db is the main one");

            var notes = (Repo<Object, Long>) field(store, "notes");
            var posts = (Repo<Object, Long>) field(store, "posts");
            Object note = c.type("t.Note").getConstructors()[0].newInstance(1L, "a");
            Object post = c.type("t.Post").getConstructors()[0].newInstance(1L, "b");
            notes.save(note);
            posts.save(post);
            assertEquals(1, notes.all().size());
            assertEquals(1, posts.all().size());

            // one transaction, one database written: the other write is refused and the first is rolled back
            DataException refused = assertThrows(DataException.class, () -> Transaction.run(() -> {
                main.sql("delete from note").update();
                blog.sql("delete from post").update();
            }));
            assertTrue(refused.getMessage().contains("separately"), refused.getMessage());
            assertEquals(1, notes.all().size());
            assertEquals(1, posts.all().size());

            // reading the other one is fine, and writing it apart from the transaction is too
            Transaction.run(() -> {
                main.sql("delete from note").update();
                assertEquals(1, posts.all().size());
                Transaction.separately(() -> blog.sql("delete from post").update());
            });
            assertEquals(0, notes.all().size());
            assertEquals(0, posts.all().size());
        }
    }

    @Test void twoNamesForOneDatabaseStopTheStart() throws Exception {
        Compile c = compile(APP, NOTE, POST).expectSuccess();
        String same = memory("same");
        Exception e = assertThrows(Exception.class, () -> start(c, same, same).close());
        StringBuilder said = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause()) said.append(t.getMessage()).append('\n');
        assertTrue(said.toString().contains("one and the same"), said.toString());
    }

    @Test void mistakesDoNotCompile() throws Exception {
        refused("there is no database \"blog\"", "@App @Use(Database.class) public class Main { }", POST);
        refused("add @Use(Database.class)", "@App @Databases(\"blog\") public class Main { }");
        refused("not a name for a database", "@App @Use(Database.class) @Databases(\"url\") public class Main { }");
        refused("cannot cross databases", APP, NOTE, "@Table(db = \"blog\") public record Post(@Id long id, long noteId, @Link(\"noteId\") One<Note> note) { }");
        refused("another database", APP, NOTE, POST, "public interface Posts extends Repo<Post, Long> { @Query(\"select * from note\") java.util.List<Note> stray(); }",
                "@Component public class Store { public Store(Posts posts) { } }");
        refused("name the parameter", APP, "@Component public class Store { public Store(Db other) { } }");
    }

    private void refused(String why, String... sources) throws Exception {
        Compile c = compile(sources);
        assertTrue(!c.ok && c.errors().contains(why), c.errors());
    }
}
