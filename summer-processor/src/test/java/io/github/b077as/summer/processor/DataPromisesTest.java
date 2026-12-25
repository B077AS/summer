package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.Pool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What goes wrong quietly: one application, a check for each way data could be lost, changed or misread, on every database. */
class DataPromisesTest {
    private static final List<String> KINDS = List.of("h2", "sqlite", "postgres", "mysql", "mariadb");
    private static final String DATA = "import io.github.b077as.summer.data.*; import java.time.*; import java.math.BigDecimal; "
            + "import java.util.concurrent.atomic.*; ";
    private static final String MAIN = "@App @Use(Database.class) public class Main { }";
    @TempDir static Path shared;
    @TempDir Path dir;

    private static final Map<String, Container> RUNNING = new HashMap<>();
    private static Compile shop;

    private static Compile compile(Path out, String... bodies) throws Exception {
        String[] sources = new String[bodies.length];
        for (int i = 0; i < bodies.length; i++) sources[i] = DATA + bodies[i];
        return new Compile(out.resolve("c" + System.nanoTime())).sources("t", sources);
    }

    private static String url(String kind, Path dir) throws SQLException {
        if (kind.equals("h2")) return "jdbc:h2:mem:p" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        if (kind.equals("sqlite")) return "jdbc:sqlite:" + dir.resolve(System.nanoTime() + ".db");
        String real = TestDb.server(kind);
        Assumptions.assumeTrue(real != null, "no " + kind + " given");
        try (Connection c = DriverManager.getConnection(real); Statement s = c.createStatement()) {
            for (String t : List.of("team_member", "team", "persons", "plains", "prices", "categories", "things", "summer_schema", "summer_changes")) {
                s.execute("drop table if exists " + t + (kind.equals("postgres") ? " cascade" : ""));
            }
        }
        return real;
    }

    private static Container start(Compile c, String url, String... more) throws Exception {
        var app = c.app("t.MainWiring").property("db.url", url).property("db.schema", "apply").property("db.pool.size", "4")
                .property("db.pending", c.out.resolve("pending.sql").toString()).property("db.changes", c.out.resolve("changes").toString());
        for (int i = 0; i < more.length; i += 2) app.property(more[i], more[i + 1]);
        return app.start();
    }

    private static final String[] SHOP = {
        MAIN,
        """
        @Table("persons") public class Person {
            @Id private UUID id;
            @Unique private String email;
            @Nullable @Length(max = 10) private String nick;
            @Created private Instant createdAt;
            @Updated private Instant updatedAt;
            @Version private long version;
            public Person() { }
            public Person(String email) { this.email = email; }
            public UUID getId() { return id; } public void setId(UUID v) { id = v; }
            public String getEmail() { return email; } public void setEmail(String v) { email = v; }
            public String getNick() { return nick; } public void setNick(String v) { nick = v; }
            public Instant getCreatedAt() { return createdAt; } public void setCreatedAt(Instant v) { createdAt = v; }
            public Instant getUpdatedAt() { return updatedAt; } public void setUpdatedAt(Instant v) { updatedAt = v; }
            public long getVersion() { return version; } public void setVersion(long v) { version = v; }
        }
        """,
        """
        @Table("plains") public class Plain {
            @Id private long id;
            @Unique private String name;
            public Plain() { }
            public Plain(String name) { this.name = name; }
            public long getId() { return id; } public void setId(long v) { id = v; }
            public String getName() { return name; } public void setName(String v) { name = v; }
        }
        """,
        "@Table(\"prices\") public record Price(@Id long id, String name, BigDecimal amount, LocalTime at) { }",
        """
        @Table("categories") public record Category(@Id long id, String name, @Nullable Long parentId,
                @Link("parentId") One<Category> parent, @Link("parentId") Many<Category> children) { }
        """,
        // uq_team_member_code is the name both would have
        "@Table(\"team\") public record Team(@Id long id, @Unique String memberCode) { }",
        "@Table(\"team_member\") public record TeamMember(@Id long id, @Unique String code) { }",
        """
        public interface Persons extends Repo<Person, UUID> {
            @Query("select * from persons where email = :email") Optional<Person> byEmail(String email);
        }
        """,
        "public interface Plains extends Repo<Plain, Long> { }",
        """
        public interface Prices extends Repo<Price, Long> {
            @Query("with big as (select * from prices where amount > 1) select count(*) from big") long big();
            @Query("select * from prices where :name is null or name = :name order by id") List<Price> maybe(Optional<String> name);
            @Query("select name from prices group by name having sum(amount) > :least order by name") List<String> above(BigDecimal least);
            @Query("select max(name) from prices") String last();
            @Query("select avg(amount) from prices") long average();
        }
        """,
        """
        public interface Categories extends Repo<Category, Long> {
            @Load({"parent", "children"}) @Override List<Category> all();
        }
        """,
        "public interface Teams extends Repo<Team, Long> { }",
        "public interface Members extends Repo<TeamMember, Long> { }",
        """
        @Component public class Checks {
            private final Persons persons; private final Plains plains; private final Prices prices; private final Categories categories;
            private final Teams teams; private final Members members; private final Db db;
            public Checks(Persons persons, Plains plains, Prices prices, Categories categories, Teams teams, Members members, Db db) {
                this.persons = persons; this.plains = plains; this.prices = prices; this.categories = categories;
                this.teams = teams; this.members = members; this.db = db;
            }

            static void eq(Object expected, Object actual) {
                if (!Objects.equals(expected, actual)) throw new AssertionError("expected " + expected + ", got " + actual);
            }

            static String thrown(Runnable r) {
                try {
                    r.run();
                } catch (Throwable e) {
                    return e.getClass().getSimpleName() + ": " + e.getMessage();
                }
                return "nothing was thrown";
            }

            static void has(String part, String text) { if (!text.contains(part)) throw new AssertionError(part + " is not in: " + text); }

            public void clean() {
                for (String t : List.of("persons", "plains", "prices", "team", "team_member")) db.sql("delete from " + t).update();
                db.sql("update categories set parent_id = null").update();
                db.sql("delete from categories").update();
            }

            public void savingWhatSomeoneDeletedDoesNotBringItBack() {
                Person p = persons.save(new Person("a@x"));
                persons.delete(p.getId());
                has("Conflict", thrown(() -> persons.save(p)));
                eq(0L, persons.count());
            }

            public void anObjectWhoseInsertFailedCanBeCorrectedAndSaved() {
                persons.save(new Person("a@x"));
                Person p = new Person("a@x");
                has("Duplicate", thrown(() -> persons.save(p)));
                eq(null, p.getId());
                eq(0L, p.getVersion());
                eq(null, p.getCreatedAt());
                p.setEmail("b@x");
                persons.save(p);
                eq(1L, p.getVersion());
                eq(2L, persons.count());
            }

            public void aRollbackGivesObjectsBackAsTheyWere() {
                Person old = persons.save(new Person("old@x"));
                Person p = new Person("a@x");
                Plain n = new Plain("n");
                has("no", thrown(() -> Transaction.run(() -> {
                    persons.save(p); p.setNick("k"); persons.save(p); plains.save(n);
                    persons.save(old); persons.save(old);
                    eq(2L, p.getVersion()); eq(3L, old.getVersion()); eq(true, n.getId() > 0);
                    throw new IllegalStateException("no");
                })));
                eq(null, p.getId()); eq(0L, p.getVersion()); eq(0L, n.getId()); eq(1L, old.getVersion());
                eq("k", p.getNick());
                Transaction.run(() -> { persons.save(p); plains.save(n); persons.save(old); });
                eq(2L, persons.count()); eq(1L, plains.count()); eq(2L, old.getVersion());
            }

            public void savingAnUnchangedRowIsNotAnInsert() {
                Plain n = plains.save(new Plain("n"));
                plains.save(n); plains.save(n);
                eq(1L, plains.count());
                Person p = persons.save(new Person("a@x"));
                persons.save(p);
                eq(2L, persons.find(p.getId()).orElseThrow().getVersion());
            }

            public void aReadOnlyTransactionCannotWriteOnAnyDatabase() {
                has("DataException", thrown(() -> Transaction.call(true, () -> plains.save(new Plain("n")))));
                has("DataException", thrown(() -> Transaction.call(true, () -> db.sql("/* x */ delete from plains").update())));
                eq(0L, plains.count());
                eq(0L, Transaction.call(true, () -> plains.count()));
                eq(1L, Transaction.call(true, () -> db.sql("select 1 as \\"update\\"").one(Long.class)));
                plains.save(new Plain("after"));
            }

            public void returningIsAWriteToo() {
                String text = "insert into plains (name) values (:n) returning id";
                try { db.sql(text).bind("n", "probe").one(Long.class); } catch (DataException none) { return; }
                has("read-only", thrown(() -> Transaction.call(true, () -> db.sql(text).bind("n", "x").one(Long.class))));
                eq(1L, plains.count());
            }

            public void moneyIsNeverChangedQuietly() {
                BigDecimal much = new BigDecimal("123456789012345.6789");
                String refused = thrown(() -> prices.save(new Price(0, "much", much, LocalTime.NOON)));
                if (refused.equals("nothing was thrown")) eq(0, prices.all().getFirst().amount().compareTo(much));
                else has("digits", refused);
                db.sql("delete from prices").update();
                prices.save(new Price(0, "a", new BigDecimal("0.10"), LocalTime.NOON));
                prices.save(new Price(0, "b", new BigDecimal("1234567.8901"), LocalTime.NOON));
                eq(0, prices.all().getLast().amount().compareTo(new BigDecimal("1234567.8901")));
            }

            public void moneyIsComparedAsANumber() {
                prices.save(new Price(0, "a", new BigDecimal("5.50"), LocalTime.NOON));
                prices.save(new Price(0, "a", new BigDecimal("5.50"), LocalTime.NOON));
                prices.save(new Price(0, "b", new BigDecimal("9.00"), LocalTime.NOON));
                eq(List.of("a"), prices.above(new BigDecimal("10")));
                eq(List.of("a", "b"), prices.above(new BigDecimal("8.99")));
            }

            public void aTimeKeepsItsFraction() {
                prices.save(new Price(0, "a", BigDecimal.ONE, LocalTime.of(10, 15, 30, 250_000_000)));
                eq(LocalTime.of(10, 15, 30, 250_000_000), prices.all().getFirst().at());
            }

            public void aFractionDoesNotBecomeAWholeNumber() {
                prices.save(new Price(0, "a", new BigDecimal("1"), LocalTime.NOON));
                prices.save(new Price(0, "b", new BigDecimal("2"), LocalTime.NOON));
                has("whole number", thrown(prices::average));
                prices.save(new Price(0, "c", new BigDecimal("3"), LocalTime.NOON));
                eq(2L, prices.average());
                eq(6L, db.sql("select sum(amount) from prices").one(Long.class));
            }

            public void aSelectThatBeginsWithWithCanReturnANumber() {
                prices.save(new Price(0, "a", new BigDecimal("2"), LocalTime.NOON));
                eq(1L, prices.big());
            }

            public void anEmptyOptionalIsATypedNull() {
                prices.save(new Price(0, "a", BigDecimal.ONE, LocalTime.NOON));
                prices.save(new Price(0, "b", BigDecimal.ONE, LocalTime.NOON));
                eq(2, prices.maybe(Optional.empty()).size());
                eq(1, prices.maybe(Optional.of("b")).size());
            }

            public void aNullIsNotCalledAMissingRow() { has("null", thrown(prices::last)); }

            public void twoIndexesOfOneNameBothExist() {
                teams.save(new Team(0, "x"));
                members.save(new TeamMember(0, "x"));
                has("Duplicate", thrown(() -> teams.save(new Team(0, "x"))));
                has("Duplicate", thrown(() -> members.save(new TeamMember(0, "x"))));
            }

            public void rowsCanPointToTheirOwnTableAndManyIsInOrder() {
                Category root = categories.save(new Category(0, "root", null, null, null));
                List<Long> made = new ArrayList<>();
                for (int i = 0; i < 20; i++) made.add(categories.save(new Category(0, "c" + i, root.id(), null, null)).id());
                for (int i = 0; i < 20; i += 2) db.sql("update categories set name = 'z' where id = :id").bind("id", made.get(i)).update();
                List<Category> all = categories.all();
                eq(made, all.getFirst().children().get().stream().map(Category::id).toList());
                eq("root", all.get(5).parent().get().name());
                eq(null, all.getFirst().parent().get());
            }

            public void aStringThatIsTooLongIsRefused() {
                Person p = new Person("a@x");
                p.setNick("12345678901");
                has("DataException", thrown(() -> persons.save(p)));
                p.setNick("\\ud83d\\ude00".repeat(5));
                persons.save(p);
                eq(p.getNick(), persons.byEmail("a@x").orElseThrow().getNick());
            }

            public void anyStatementCanBeRunForItsEffect() {
                db.sql("select 1").update();
                eq(1, db.sql("insert into plains (name) values ('q')").update());
            }

            public void anotherVersionMayAddAColumnMeanwhile() {
                Plain n = plains.save(new Plain("n"));
                Transaction.run(() -> { for (int i = 0; i < 12; i++) plains.find(n.getId()); });
                db.sql("alter table plains add column later varchar(10)").update();
                try {
                    Transaction.run(() -> eq("n", plains.find(n.getId()).orElseThrow().getName()));
                } finally {
                    db.sql("alter table plains drop column later").update();
                }
            }
        }
        """};

    static Stream<Arguments> everything() {
        return KINDS.stream().flatMap(kind -> java.util.regex.Pattern.compile("public void (\\w+)\\(\\)").matcher(SHOP[SHOP.length - 1]).results()
                .map(m -> m.group(1)).filter(name -> !name.equals("clean")).map(name -> Arguments.of(kind, name)));
    }

    @ParameterizedTest @MethodSource("everything")
    void holds(String kind, String check) throws Throwable {
        if (!kind.equals("h2") && !kind.equals("sqlite")) Assumptions.assumeTrue(TestDb.server(kind) != null, "no " + kind + " given");
        if (shop == null) shop = compile(shared, SHOP).expectSuccess();
        if (!RUNNING.containsKey(kind)) RUNNING.put(kind, start(shop, url(kind, shared)));
        Container app = RUNNING.get(kind);
        Object checks = app.get(shop.type("t.Checks"));
        checks.getClass().getMethod("clean").invoke(checks);
        try {
            checks.getClass().getMethod(check).invoke(checks);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
        assertEquals(0, app.get(Pool.class).inUse());
    }

    @AfterAll static void stop() {
        RUNNING.values().forEach(Container::close);
        RUNNING.clear();
        shop = null;
    }

    private static String deep(Throwable e) {
        StringBuilder out = new StringBuilder();
        for (; e != null; e = e.getCause()) out.append(e.getMessage()).append('\n');
        return out.toString();
    }

    private static final String THING = "@Table(\"things\") public record Thing(@Id long id, String someName) { }";
    private static final String USES = "@Component public class Uses { public Uses(Things things) { } }";

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aQueryThatCannotWorkStopsTheStart(String kind) throws Exception {
        String url = url(kind, dir);
        Map<String, String> wrong = Map.of(
                "@Query(\"select nmae from things\") List<String> bad();", "nmae",
                "@Query(\"selct 1 from things\") int bad();", "selct",
                "record Total(String someName, long total) { } @Query(\"select some_name, count(*) from things group by some_name\") List<Total> bad();", "no column total",
                "@Query(\"select id from things\") List<Thing> bad();", "no column some_name");
        for (var w : wrong.entrySet()) {
            Compile c = compile(dir, MAIN, THING, "public interface Things extends Repo<Thing, Long> { " + w.getKey() + " }", USES).expectSuccess();
            String why = "";
            try (Container app = start(c, url)) {
                assertTrue(app != null);
            } catch (Exception e) {
                why = deep(e);
            }
            assertTrue(why.contains(w.getValue()) && why.contains("Things.bad"), kind + ", " + w.getKey() + ": " + why);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aChangeFileCanDoWhatSummerRefuses(String kind) throws Exception {
        String url = url(kind, dir);
        Compile one = compile(dir, MAIN, "@Table(\"things\") public record Thing(@Id long id, String size, @Nullable String note) { }").expectSuccess();
        try (Container app = start(one, url)) {
            app.get(io.github.b077as.summer.data.Db.class).sql("insert into things (size, note) values ('41', null)").update();
        }
        Compile two = compile(dir, MAIN, "@Table(\"things\") public record Thing(@Id long id, int size, String note) { }",
                "public interface Things extends Repo<Thing, Long> { }", "@Component public class Uses { public final Things things; public Uses(Things t) { things = t; } }").expectSuccess();
        String refused = deep(assertThrows(Exception.class, () -> start(two, url)));
        assertTrue(refused.contains("things.size") && refused.contains("things.note") && refused.contains("change file"), refused);
        Files.createDirectories(two.out.resolve("changes"));
        Files.writeString(two.out.resolve("changes/0001-size.sql"), (kind.equals("postgres") ? "alter table things alter column size type integer using size::integer;"
                : kind.equals("sqlite") ? "update things set size = trim(size);"
                : kind.equals("h2") ? "alter table things alter column size set data type integer;" : "alter table things modify column size integer not null;")
                + " update things set note = 'none' where note is null;");
        for (int i = 0; i < 2; i++) {
            try (Container app = start(two, url)) {
                assertEquals("[Thing[id=1, size=41, note=none]]", app.get(two.type("t.Uses")).getClass().getField("things").get(app.get(two.type("t.Uses"))) instanceof
                        io.github.b077as.summer.data.Repo<?, ?> r ? r.all().toString() : "");
                assertThrows(io.github.b077as.summer.data.DataException.class, () -> app.get(io.github.b077as.summer.data.Db.class)
                        .sql("insert into things (size, note) values (1, null)").update());
            }
        }
    }

    @Test void aChangeFileThatDoesNotDoItIsNotBelieved() throws Exception {
        String url = url("h2", dir);
        start(compile(dir, MAIN, "@Table(\"things\") public record Thing(@Id long id, String size) { }").expectSuccess(), url).close();
        Compile two = compile(dir, MAIN, "@Table(\"things\") public record Thing(@Id long id, int size) { }").expectSuccess();
        Files.createDirectories(two.out.resolve("changes"));
        Files.writeString(two.out.resolve("changes/0001-size.sql"), "update things set size = '1'");
        String refused = deep(assertThrows(Exception.class, () -> start(two, url).close()));
        assertTrue(refused.contains("the type of the column is still"), refused);
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void anotherKeyIsNotIgnored(String kind) throws Exception {
        String url = url(kind, dir);
        start(compile(dir, MAIN, "@Table(\"things\") public record Thing(@Id UUID a, UUID b) { }").expectSuccess(), url).close();
        Compile two = compile(dir, MAIN, "@Table(\"things\") public record Thing(@Id UUID a, @Id UUID b) { }").expectSuccess();
        String refused = deep(assertThrows(Exception.class, () -> start(two, url).close()));
        assertTrue(refused.contains("things") && refused.contains("@Id"), refused);
        if (kind.equals("sqlite")) return;        // it cannot change a key: the file would have to make the table anew
        Files.createDirectories(two.out.resolve("changes"));
        Files.writeString(two.out.resolve("changes/0001-key.sql"), kind.equals("postgres") ? "alter table things drop constraint things_pkey, add primary key (a, b)"
                : kind.equals("h2") ? "alter table things drop primary key; alter table things add primary key (a, b)" : "alter table things drop primary key, add primary key (a, b)");
        for (int i = 0; i < 2; i++) start(two, url).close();
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void longNamesDoNotLoseAnIndex(String kind) throws Exception {
        String url = url(kind, dir);
        String same = "aRatherLongNameForAColumnThatGoesOnAndOnUntil";
        Compile c = compile(dir, MAIN, "@Table(\"things\") public record Thing(@Id long id, @Unique @Length(max = 40) String " + same + "A, @Unique @Length(max = 40) String " + same + "B) { }").expectSuccess();
        for (int i = 0; i < 2; i++) start(c, url).close();
        try (Container app = start(c, url)) {
            var db = app.get(io.github.b077as.summer.data.Db.class);
            String column = Rows.column(same);
            String insert = "insert into things (" + column + "_a, " + column + "_b) values (:a, :b)";
            db.sql(insert).bind("a", "1").bind("b", "1").update();
            assertThrows(io.github.b077as.summer.data.DataException.Duplicate.class, () -> db.sql(insert).bind("a", "1").bind("b", "2").update());
            assertThrows(io.github.b077as.summer.data.DataException.Duplicate.class, () -> db.sql(insert).bind("a", "2").bind("b", "1").update());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"mysql", "mariadb"})
    void aLenientServerStillRefusesWhatDoesNotFit(String kind) throws Exception {
        String url = url(kind, dir);
        try (Container app = start(compile(dir, MAIN, "@Table(\"things\") public record Thing(@Id long id, @Length(max = 5) String name) { }").expectSuccess(),
                url + "&sessionVariables=sql_mode=''")) {
            var db = app.get(io.github.b077as.summer.data.Db.class);
            assertThrows(io.github.b077as.summer.data.DataException.class, () -> db.sql("insert into things (name) values ('123456')").update());
        }
    }

    @Test void deadConnectionsAreReplaced() throws Exception {
        String url = url("postgres", dir);
        try (Pool pool = Pool.of(url, "", "", 4)) {
            List<Connection> all = List.of(pool.getConnection(), pool.getConnection(), pool.getConnection());
            for (Connection c : all) c.close();
            try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
                s.execute("select pg_terminate_backend(pid) from pg_stat_activity where datname = current_database() and pid <> pg_backend_pid()");
            }
            int failed = 0;
            for (int i = 0; i < 12; i++) {
                try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
                    s.execute("select 1");
                } catch (SQLException e) {
                    failed++;
                }
            }
            assertTrue(failed <= 3, failed + " failures: each dead connection may be met once");
        }
    }

    @Test void aLongTransactionDoesNotCollectItsStatements() throws Exception {
        try (Pool pool = new Pool(url("h2", dir), "", "", 1, Duration.ofSeconds(1), Duration.ofMinutes(1), java.util.Map.of()); Connection c = pool.getConnection()) {
            for (int i = 0; i < 5000; i++) c.prepareStatement("select 1").close();
            var kept = c.getClass().getDeclaredField("statements");
            kept.setAccessible(true);
            assertTrue(((java.util.Collection<?>) kept.get(c)).size() < 200, "closed statements are kept until the connection goes back");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aRenamedEnumTakesConstantsAddedLater(String kind) throws Exception {
        String url = url(kind, dir);
        String[] later = {
                "@Table(\"things\") public record Thing(@Id long id, State state, State other) { public enum State { NEW, DONE } }",
                "@Table(\"team\") @Was(\"things\") public record Thing(@Id long id, @Was(\"state\") State mood, State other) { public enum State { NEW, DONE } }",
                "@Table(\"team\") public record Thing(@Id long id, State mood, State other) { public enum State { NEW, DONE, LATE } }"};
        for (int i = 0; i < later.length; i++) {
            try (Container app = start(compile(dir, MAIN, later[i]).expectSuccess(), url)) {
                var db = app.get(io.github.b077as.summer.data.Db.class);
                if (i == 0) db.sql("insert into things (state, other) values ('DONE', 'NEW')").update();
                if (i == 1) assertThrows(io.github.b077as.summer.data.DataException.class, () -> db.sql("insert into team (mood, other) values ('LATE', 'NEW')").update());
                if (i == 2) {
                    db.sql("insert into team (mood, other) values ('LATE', 'LATE')").update();
                    assertThrows(io.github.b077as.summer.data.DataException.class, () -> db.sql("insert into team (mood, other) values ('NEW', 'ODD')").update());
                }
            }
        }
    }

    /** H2, MySQL and MariaDB commit each statement: the next start has to find out how far the last one came. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aSchemaChangeThatFailedHalfwayIsFinishedByTheNextStart(String kind) throws Exception {
        String url = url(kind, dir);
        String[] types = {MAIN,
                "@Table(\"things\") public record Thing(@Id long id, @Unique String name, State state) { public enum State { NEW, DONE } }",
                "@Table(\"team\") public record Team(@Id long id, long thingId, @Link(\"thingId\") One<Thing> thing) { }"};
        Compile first = compile(dir, types).expectSuccess();
        Files.createDirectories(first.out.resolve("changes"));
        Files.writeString(first.out.resolve("changes/0001-bad.sql"), "update things set nonsense = 1");
        assertThrows(Exception.class, () -> start(first, url).close());
        Files.writeString(first.out.resolve("changes/0001-bad.sql"), "update things set name = 'x'");
        for (int i = 0; i < 2; i++) {
            try (Container app = start(first, url)) {
                var db = app.get(io.github.b077as.summer.data.Db.class);
                db.sql("delete from things").update();
                db.sql("insert into things (name, state) values ('a', 'NEW')").update();
                assertThrows(io.github.b077as.summer.data.DataException.Duplicate.class, () -> db.sql("insert into things (name, state) values ('a', 'NEW')").update());
                assertThrows(io.github.b077as.summer.data.DataException.class, () -> db.sql("insert into things (name, state) values ('b', 'ODD')").update());
                assertThrows(io.github.b077as.summer.data.DataException.class, () -> db.sql("insert into team (thing_id) values (12345)").update(), "the foreign key");
            }
        }

        // and the same while a table that has rows is changed
        types[1] = "@Table(\"things\") public record Thing(@Id long id, @Was(\"name\") @Unique @Length(max = 300) String title, @Was(\"state\") State mood, "
                + "@Default(\"HIGH\") Rank rank, @Nullable Long parentId, @Link(\"parentId\") One<Thing> parent) { public enum State { NEW, DONE, LATE } public enum Rank { HIGH, LOW } }";
        Compile second = compile(dir, types).expectSuccess();
        Files.createDirectories(second.out.resolve("changes"));
        Files.writeString(second.out.resolve("changes/0001-bad.sql"), "update things set name = 'x'");
        Files.writeString(second.out.resolve("changes/0002-bad.sql"), "update things set nonsense = 1");
        assertThrows(Exception.class, () -> start(second, url).close());
        Files.writeString(second.out.resolve("changes/0002-bad.sql"), "update things set title = 'y'");
        for (int i = 0; i < 2; i++) {
            try (Container app = start(second, url)) {
                var db = app.get(io.github.b077as.summer.data.Db.class);
                db.sql("delete from things").update();
                String insert = "insert into things (title, mood, \"rank\", parent_id) values (:title, :mood, :rank, :parent)";
                db.sql(insert).bind("title", "t".repeat(280)).bind("mood", "LATE").bind("rank", "LOW").bind("parent", null).update();
                for (Object[] bad : new Object[][] {{"t".repeat(280), "NEW", "LOW", null}, {"b", "ODD", "LOW", null}, {"b", "NEW", "ODD", null}, {"b", "NEW", "LOW", 12345L}}) {
                    assertThrows(io.github.b077as.summer.data.DataException.class, () -> db.sql(insert).bind("title", bad[0]).bind("mood", bad[1]).bind("rank", bad[2])
                            .bind("parent", bad[3]).update(), java.util.Arrays.toString(bad));
                }
            }
        }
    }

    /** A start that was killed after some of its statements, or somebody who ran them by hand: the record does not know of them. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void whatIsDoneAlreadyIsNotDoneAgain(String kind) throws Exception {
        String url = url(kind, dir);
        String other = "@Table(\"plains\") public record Plain(@Id long id, %s) { public enum Mood { GOOD, BAD } }";
        boolean mysql = kind.equals("mysql") || kind.equals("mariadb");
        start(compile(dir, MAIN, "@Table(\"things\") public record Thing(@Id long id, @Unique String name, State state) { public enum State { NEW, DONE } }",
                other.formatted("String size, Mood was")).expectSuccess(), url).close();
        Compile two = compile(dir, MAIN, "@Table(\"team\") @Was(\"things\") public record Thing(@Id long id, @Was(\"name\") @Unique String title, State state, "
                + "long plainId, @Link(\"plainId\") One<Plain> plain) { public enum State { NEW, DONE, LATE } }",
                other.formatted((kind.equals("sqlite") ? "String size" : "int size") + ", @Was(\"was\") Mood mood")).expectSuccess();
        try (Container app = start(compile(dir, MAIN).expectSuccess(), url, "db.schema", "off")) {
            var db = app.get(io.github.b077as.summer.data.Db.class);
            db.sql("alter table things rename to team").update();
            db.sql("alter table team rename column name to title").update();
            db.sql(mysql ? "drop index uq_things_name on team" : "drop index uq_things_name").update();
            db.sql("create unique index uq_team_title on team (title)").update();
            if (!kind.equals("sqlite")) db.sql("alter table plains drop constraint ck_plains_was").update();
            db.sql("alter table plains rename column was to mood").update();
            if (mysql) db.sql("alter table plains modify column size integer not null").update();
            else if (kind.equals("h2")) db.sql("alter table plains alter column size set data type integer").update();
            else if (kind.equals("postgres")) db.sql("alter table plains alter column size type integer using size::integer").update();
        }
        for (int i = 0; i < 2; i++) {
            try (Container app = start(two, url)) {
                var db = app.get(io.github.b077as.summer.data.Db.class);
                String insert = "insert into team (title, state, plain_id) values (:title, :state, :plain)";
                long plain = i + 1;
                db.sql("insert into plains (id, size, mood) values (:id, 5, 'BAD')").bind("id", plain).update();
                assertThrows(io.github.b077as.summer.data.DataException.class, () -> db.sql("insert into plains (id, size, mood) values (:id, 5, 'ODD')").bind("id", plain + 100).update());
                String title = "t" + i;
                db.sql(insert).bind("title", title).bind("state", "LATE").bind("plain", plain).update();
                assertThrows(io.github.b077as.summer.data.DataException.Duplicate.class, () -> db.sql(insert).bind("title", title).bind("state", "NEW").bind("plain", plain).update());
                assertThrows(io.github.b077as.summer.data.DataException.class, () -> db.sql(insert).bind("title", "x").bind("state", "ODD").bind("plain", plain).update());
                assertThrows(io.github.b077as.summer.data.DataException.class, () -> db.sql(insert).bind("title", "x").bind("state", "NEW").bind("plain", 999L).update());
            }
        }
    }

    @Test void aConstructorMayAlreadyUseTheTables() throws Exception {
        Compile c = compile(dir, MAIN, THING, "public interface Things extends Repo<Thing, Long> { }",
                "@Component public class Uses { public Uses(Things things) { if (things.count() == 0) things.save(new Thing(0, \"first\")); } }").expectSuccess();
        String url = url("h2", dir);
        for (int i = 0; i < 2; i++) {
            try (Container app = start(c, url)) {
                assertEquals(1L, app.get(io.github.b077as.summer.data.Db.class).sql("select count(*) from things").one(Long.class));
            }
        }
    }

    @Test void queriesTheBuildAccepts() throws Exception {
        compile(dir, MAIN, THING, """
                public interface Things extends Repo<Thing, Long> {
                    @Query("explain select * from things") List<String> plan();
                    @Query("values (1), (2)") List<Long> numbers();
                    @Query("(select some_name from things) union (select some_name from things)") List<String> both();
                    @Query("select 1") void nothing();
                    @Query("truncate table things") void clear();
                    @Query("select count(*) from things where data ?? 'k'") long json();
                    @Query("select * from things where some_name in (:db, :one, :row, :found) order by id")
                    Page<Thing> page(String db, String one, String row, String found, io.github.b077as.summer.core.PageRequest page);
                    @Query("select * from things where some_name in (:db, :one, :row)") Optional<Thing> named(String db, String one, String row);
                    @Override Optional<Thing> find(Long row);
                    @Override Page<Thing> all(io.github.b077as.summer.core.PageRequest page);
                }
                """, USES, """
                @Component public class Many {
                    @Tx public void many(String... names) { }
                }
                """).expectSuccess();
    }

    @Test void whatTheBuildRefuses() throws Exception {
        Compile c = compile(dir, MAIN, THING, """
                public interface Things extends Repo<Thing, Long> {
                    @Query("select * from things") Page<Thing> page(io.github.b077as.summer.core.PageRequest page);
                    @Query("delete from things") List<String> gone();
                }
                """, USES);
        assertFalse(c.ok);
        assertTrue(c.errors().contains("order by"), c.errors());
        assertTrue(c.errors().contains("returns void, int, long or boolean"), c.errors());

        // the two would be swapped, and nobody would be told
        Compile swapped = compile(dir, MAIN, """
                @Table("things") public class Thing {
                    @Id private final long id; private final String name; private final String email;
                    public Thing(long id, String email, String name) { this.id = id; this.name = name; this.email = email; }
                    public long getId() { return id; } public String getName() { return name; } public String getEmail() { return email; }
                }
                """, "public interface Things extends Repo<Thing, Long> { }", USES);
        assertFalse(swapped.ok);
        assertTrue(swapped.errors().contains("constructor"), swapped.errors());
    }
}
