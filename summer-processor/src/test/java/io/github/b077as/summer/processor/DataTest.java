package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.DataException;
import io.github.b077as.summer.data.Db;
import io.github.b077as.summer.data.Pool;
import io.github.b077as.summer.data.Transaction;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The same contract on every database. PostgreSQL runs when {@code -Dsummer.test.jdbc} names one. */
class DataTest {
    @TempDir Path dir;

    private String url(String kind) {
        return switch (kind) {
            case "h2" -> "jdbc:h2:mem:d" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
            case "sqlite" -> "jdbc:sqlite:" + dir.resolve(System.nanoTime() + ".db");
            default -> {
                String real = TestDb.server(kind);
                Assumptions.assumeTrue(real != null, "no " + kind + " given");
                yield real;
            }
        };
    }

    private Compile app() throws Exception {
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t",
                "@App @Use(io.github.b077as.summer.data.Database.class) public class Main { }",
                "public enum Role { USER, ADMIN }",
                "@io.github.b077as.summer.data.Row public record Item(UUID id, String userName, int age, boolean active, Role role, "
                        + "Optional<String> note, java.math.BigDecimal price, java.time.Instant createdAt, java.time.LocalDate onDay, "
                        + "java.time.LocalDateTime seen, byte[] photo, Long score) { }").expectSuccess();
    }

    private static String field(Object record, String name) throws Exception {
        var m = record.getClass().getDeclaredMethod(name);
        m.setAccessible(true);
        Object v = m.invoke(record);
        return v instanceof byte[] b ? java.util.Arrays.toString(b) : String.valueOf(v);
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void valuesGoInAndComeBack(String kind) throws Exception {
        String url = url(kind);
        Compile c = app();
        try (Container app = c.app("t.MainWiring").property("db.url", url).start()) {
            Db db = app.get(Db.class);
            db.sql("drop table if exists item").update();
            boolean mysql = kind.equals("mysql") || kind.equals("mariadb");
            String bytes = kind.equals("postgres") ? "bytea" : "blob";
            String moment = kind.equals("postgres") ? "timestamptz" : mysql ? "datetime(6)" : "timestamp with time zone";
            String id = kind.equals("sqlite") ? "text" : mysql ? "char(36)" : "uuid";
            db.sql("create table item (id " + id + " primary key, user_name varchar(40) not null unique, age int not null, "
                    + "active boolean not null, role varchar(10) not null, note varchar(100), price decimal(10,2), created_at "
                    + moment + ", on_day date, seen " + (mysql ? "datetime(6)" : "timestamp") + ", photo " + bytes + ", score bigint)").update();

            UUID first = UUID.randomUUID();
            Instant created = Instant.parse("2026-03-01T10:15:30.123456Z");
            Object role = c.type("t.Role").getEnumConstants()[1];
            var insert = "insert into item values (:id, :name, :age, :active, :role, :note, :price, :created, :day, :seen, :photo, :score)";
            assertEquals(1, db.sql(insert).bind("id", first).bind("name", "o'brien; --").bind("age", 30).bind("active", true)
                    .bind("role", role).bind("note", Optional.of("hi :there ?")).bind("price", new BigDecimal("12.50"))
                    .bind("created", created).bind("day", LocalDate.of(2026, 3, 1)).bind("seen", LocalDateTime.of(2026, 3, 1, 9, 0))
                    .bind("photo", new byte[] {1, 2}).bind("score", 5L).update());
            db.sql(insert).bind("id", UUID.randomUUID()).bind("name", "bob").bind("age", 40).bind("active", false).bind("role", role)
                    .bind("note", Optional.empty()).bind("price", null).bind("created", null).bind("day", null).bind("seen", null)
                    .bind("photo", null).bind("score", null).update();

            @SuppressWarnings("unchecked") Class<Object> item = (Class<Object>) c.type("t.Item");
            Object one = db.sql("select * from item where user_name like :name").bind("name", "o%").one(item);
            assertEquals(first.toString(), field(one, "id"));
            assertEquals("o'brien; --", field(one, "userName"));
            assertEquals("30 true ADMIN", field(one, "age") + " " + field(one, "active") + " " + field(one, "role"));
            assertEquals("Optional[hi :there ?]", field(one, "note"));
            assertEquals(0, new BigDecimal(field(one, "price")).compareTo(new BigDecimal("12.5")));
            assertEquals(created.toString(), field(one, "createdAt"));
            assertEquals("2026-03-01 2026-03-01T09:00", field(one, "onDay") + " " + field(one, "seen"));
            assertEquals("[1, 2] 5", field(one, "photo") + " " + field(one, "score"));

            Object empty = db.sql("select * from item where user_name = 'bob' and ':no' <> '' -- :nor this\n").one(item);
            assertEquals("Optional.empty null null null", field(empty, "note") + " " + field(empty, "price") + " "
                    + field(empty, "createdAt") + " " + field(empty, "score"));

            assertEquals(List.of("bob", "o'brien; --"), db.sql("select user_name from item where age in (:ages) order by user_name")
                    .bind("ages", List.of(30, 40)).list(String.class));
            assertEquals(List.of(), db.sql("select user_name from item where age in (:ages)").bind("ages", List.of()).list(String.class));
            assertEquals(2L, db.sql("select count(*) from item").one(Long.class));
            assertTrue(db.sql("select user_name from item where age = :a").bind("a", 99).find(String.class).isEmpty());

            var duplicate = assertThrows(DataException.Duplicate.class, () -> db.sql("insert into item (id, user_name, age, active, role) "
                    + "values (:id, :name, 1, :active, 'USER')").bind("id", UUID.randomUUID()).bind("name", "bob").bind("active", true).update());
            assertTrue(duplicate.getMessage().contains(":name"), duplicate.getMessage());
            assertEquals(0, app.get(Pool.class).inUse());
        }
    }

    @Test void mistakesAreNamed() throws Exception {
        Compile c = app();
        try (Container app = c.app("t.MainWiring").property("db.url", url("h2")).start()) {
            Db db = app.get(Db.class);
            assertMessage("nothing is bound to :a", () -> db.sql("select :a").list(String.class));
            assertMessage("the SQL has no :b", () -> db.sql("select 1").bind("b", 1).list(String.class));
            assertMessage("write :name, not ?", () -> db.sql("select ?").list(String.class));
            assertMessage("empty list", () -> db.sql("select 1 where 1 not in (:x)").bind("x", List.of()).list(Long.class));
            // null among the values would make every "not in" false: nothing found, without a word
            assertMessage("empty list", () -> db.sql("select 1 where 1 not in (0, :x)").bind("x", List.of()).list(Long.class));
            assertMessage("empty list", () -> db.sql("select 1 where not (1 in (:x))").bind("x", List.of()).list(Long.class));
            assertEquals(List.of(1L), db.sql("select 1 where not (1 = 2) and 1 not in (2) or 1 in (:x)").bind("x", List.of()).list(Long.class));
            assertMessage("more than one row", () -> db.sql("select * from system_range(1, 2)").find(Long.class));
            assertMessage("put @Row on the record", () -> db.sql("select 1").list(Thread.class));
            @SuppressWarnings("unchecked") Class<Object> item = (Class<Object>) c.type("t.Item");
            assertMessage("no column user_name", () -> db.sql("select random_uuid() as id").list(item));
        }
    }

    private static void assertMessage(String part, Runnable run) {
        var e = assertThrows(DataException.class, run::run);
        assertTrue(e.getMessage().contains(part), e.getMessage());
    }

    /** Someone sends 1e400 as a price: the row would be there, and nobody could read the table any more. */
    @Test void sqliteKeepsNothingThatCannotBeReadAgain() {
        try (Pool pool = Pool.of(url("sqlite"), "", "", 2)) {
            Db db = Db.of(pool);
            db.sql("create table t (price numeric(19, 4), day text)").update();
            for (String much : List.of("1e400", "-1e999")) {
                assertMessage("this large", () -> db.sql("insert into t (price) values (:p)").bind("p", new BigDecimal(much)).update());
            }
            assertEquals(List.of(), db.sql("select price from t").list(BigDecimal.class));
            LocalDateTime old = LocalDateTime.of(-4, 1, 2, 3, 4);        // 5 BC, once kept as 5 AD
            db.sql("insert into t (day) values (:d)").bind("d", old).update();
            assertEquals(old, db.sql("select day from t").one(LocalDateTime.class));
        }
    }

    @Test void aCommentBeforeAStatementChangesNothing() {
        try (Pool pool = Pool.of(url("sqlite"), "", "", 2)) {
            Db db = Db.of(pool);
            db.sql("create table t (x int)").update();
            db.sql("insert into t values (1)").update();
            Transaction.run(() -> assertEquals(1, db.sql("-- all\n/* of\nthem */ select x from t").each(Long.class, x -> {
                assertTrue(db.sql("select count(*) from t").one(Long.class) < 50, "it reads what it writes");
                db.sql("insert into t values (2)").update();
            })));
            assertThrows(DataException.class, () -> Transaction.call(true,
                    () -> db.sql("with a as (select 5 as x) insert or replace into t select x from a").update()));
            assertEquals(2, db.sql("select count(*) from t").one(Long.class));
        }
    }

    /** The data is committed: whoever saved it must not be told that it failed, and the other actions still run. */
    @Test void whatFailsAfterTheCommitStaysThere() {
        try (Pool pool = Pool.of(url("h2"), "", "", 2)) {
            Db db = Db.of(pool);
            db.sql("create table t (x int)").update();
            List<String> ran = new ArrayList<>();
            Transaction.run(() -> {
                db.sql("insert into t values (1)").update();
                Transaction.afterCommit(() -> Transaction.run(() -> { throw new java.io.IOException("no mail today"); }));
                Transaction.afterCommit(() -> ran.add("second"));
            });
            assertEquals(List.of("second"), ran);
            assertEquals(0, pool.inUse());
        }
    }

    @Test void aRowTypeThatCannotBeReadFailsTheBuild() throws Exception {
        Compile c = new Compile(dir.resolve("bad")).sources("t", "@App public class Main { }",
                "@io.github.b077as.summer.data.Row public record Bad(Thread thread) { }");
        assertFalse(c.ok);
        assertTrue(c.errors().contains("a @Row cannot read thread"), c.errors());
    }

    @Test void aDatabaseThatIsNotSupportedStopsTheStart() {
        for (String url : List.of("jdbc:oracle:thin:scott/tiger@//db/x", "jdbc:sqlserver://db;password=tiger", "jdbc:p6spy:h2:mem:x", "postgresql://u:tiger@db/x",
                "jdbc:db2:x\ntiger", "x\ntiger", "jdbc:tiger", " jdbc:h2:tiger")) {
            String said = assertThrows(IllegalArgumentException.class, () -> Pool.of(url, "", "", 1)).getMessage();
            assertTrue(said.startsWith("db.url: Summer works with PostgreSQL, MySQL, MariaDB, SQLite and H2") && !said.contains("tiger"), said);
        }
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Pool.of("jdbc:oracle:thin:@x", "", "", 1)).getMessage().endsWith("not with jdbc:oracle"));
    }

    @Test void thePoolIsBoundedAndHandsBackCleanConnections() throws Exception {
        String url = url("h2");
        try (Pool pool = new Pool(url, "", "", 2, java.time.Duration.ofMillis(200), java.time.Duration.ofMinutes(1), java.util.Map.of())) {
            Connection first = pool.getConnection();
            Connection second = pool.getConnection();
            assertThrows(java.sql.SQLTransientConnectionException.class, pool::getConnection);
            first.setAutoCommit(false);
            Statement statement = first.createStatement();
            statement.execute("create table t (x int)");
            statement.execute("insert into t values (1)");
            first.close();
            first.close();                                       // closing twice gives back once
            assertTrue(statement.isClosed());
            assertThrows(java.sql.SQLException.class, first::createStatement);
            try (Connection again = pool.getConnection(); var rows = again.createStatement().executeQuery("select count(*) from t")) {
                assertTrue(again.getAutoCommit());
                rows.next();
                assertEquals(0, rows.getInt(1), "the unfinished transaction was rolled back");
            }
            second.close();
            assertEquals(0, pool.inUse());
        }
    }

    /** The next request would have worked in another tenant's schema. */
    @Test void whatOneCallerSetsTheNextDoesNotInherit() throws Exception {
        try (Pool pool = new Pool(url("h2"), "", "", 1, java.time.Duration.ofMillis(200), java.time.Duration.ofMinutes(1), java.util.Map.of());
             Connection keeps = java.sql.DriverManager.getConnection(url("h2"))) {
            String usual;
            try (Connection first = pool.getConnection()) {
                usual = first.getSchema();
                first.createStatement().execute("create schema if not exists tenant_a");
                first.setSchema("tenant_a");
                assertEquals("tenant_a", first.getSchema().toLowerCase(java.util.Locale.ROOT));
            }
            try (Connection next = pool.getConnection()) {
                assertEquals(usual, next.getSchema());
            }
            assertEquals(0, pool.inUse());
            assertTrue(keeps.isValid(1));
        }
        assertThrows(IllegalArgumentException.class, () -> Pool.of("jdbc:mariadb://h/db?useServerPrepStmts=false", "", "", 1));
    }

    /** As the documentation says for H2. */
    @Test void aUrlCanLimitHowLongAQueryTakes() {
        try (Pool pool = Pool.of("jdbc:h2:mem:slow;QUERY_TIMEOUT=300", "", "", 1)) {
            long started = System.nanoTime();
            assertThrows(io.github.b077as.summer.data.DataException.class, () -> io.github.b077as.summer.data.Db.of(pool)
                    .sql("select count(*) from system_range(1, 100000) a, system_range(1, 100000) b where a.x + b.x = 7").one(Long.class));
            assertTrue(System.nanoTime() - started < 10_000_000_000L);
        }
    }

    @Test void manyCallersShareFewConnections() throws Exception {
        try (Pool pool = Pool.of(url("h2"), "", "", 3); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Db db = Db.of(pool);
            List<java.util.concurrent.Future<Long>> results = new ArrayList<>();
            for (int i = 0; i < 300; i++) results.add(threads.submit(() -> db.sql("select 7").one(Long.class)));
            for (var r : results) assertEquals(7L, r.get());
            assertEquals(0, pool.inUse());
        }
    }
}
