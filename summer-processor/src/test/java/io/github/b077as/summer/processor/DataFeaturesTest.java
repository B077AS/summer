package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.Db;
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
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Saving many, reading row by row, relations of relations, JSON and types of one's own, and broken links, on every database. */
class DataFeaturesTest {
    private static final String HEAD = """
            import io.github.b077as.summer.core.*;
            import io.github.b077as.summer.data.*;
            import java.math.*;
            import java.time.*;
            import java.util.*;
            import java.util.function.*;
            """;
    private static final List<String> KINDS = List.of("h2", "sqlite", "postgres", "mysql", "mariadb");
    private static final String MAIN = "@App @Use(Database.class) public class Main { }";
    @TempDir static Path shared;
    @TempDir Path dir;

    private static final Map<String, Container> RUNNING = new HashMap<>();
    private static Compile shop;

    private static Compile compile(Path out, String... bodies) throws Exception {
        String[] sources = new String[bodies.length];
        for (int i = 0; i < bodies.length; i++) sources[i] = HEAD + bodies[i];
        return new Compile(out.resolve("c" + System.nanoTime())).sources("t", sources);
    }

    private static String url(String kind, Path dir) throws SQLException {
        if (kind.equals("h2")) return "jdbc:h2:mem:f" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        if (kind.equals("sqlite")) return "jdbc:sqlite:" + dir.resolve(System.nanoTime() + ".db");
        String real = TestDb.server(kind);
        Assumptions.assumeTrue(real != null, "no " + kind + " given");
        try (Connection c = DriverManager.getConnection(real); Statement s = c.createStatement()) {
            for (String t : List.of("f_nodes", "f_pairs", "f_photos", "f_orders", "f_notes", "f_people", "f_streets", "f_cities", "f_countries", "summer_schema", "summer_changes")) {
                s.execute("drop table if exists " + t + (kind.equals("postgres") ? " cascade" : ""));
            }
        }
        return real;
    }

    private static Container start(Compile c, String url, String schema) throws Exception {
        return c.app("t.MainWiring").property("db.url", url).property("db.schema", schema).property("db.pool.size", "4").property("db.pool.wait", "2s")
                .property("db.pending", c.out.resolve("pending.sql").toString()).property("db.changes", c.out.resolve("changes").toString()).start();
    }

    private static final String[] SHOP = {
        MAIN,
        """
        @Table("f_people") public class Person {
            @Id private UUID id;
            @Unique private String email;
            @Created private Instant createdAt;
            @Updated private Instant updatedAt;
            @Version private long version;
            public Person() { }
            public Person(String email) { this.email = email; }
            public UUID getId() { return id; } public void setId(UUID v) { id = v; }
            public String getEmail() { return email; } public void setEmail(String v) { email = v; }
            public Instant getCreatedAt() { return createdAt; } public void setCreatedAt(Instant v) { createdAt = v; }
            public Instant getUpdatedAt() { return updatedAt; } public void setUpdatedAt(Instant v) { updatedAt = v; }
            public long getVersion() { return version; } public void setVersion(long v) { version = v; }
        }
        """,
        "@Table(\"f_notes\") public record Note(@Id long id, @Unique String title, @Nullable @Text String body, @Nullable Integer rank) { }",
        "@Table(\"f_countries\") public record Country(@Id String code, String name) { }",
        "@Table(\"f_cities\") public record City(@Id long id, String name, String countryCode, @Link(\"countryCode\") One<Country> country, @Link(\"cityId\") Many<Street> streets) { }",
        "@Table(\"f_streets\") public record Street(@Id long id, String name, long cityId, @Link(\"cityId\") One<City> city) { }",
        "@Table(\"f_photos\") public record Photo(@Id int id, byte[] data, Optional<byte[]> small) { }",
        "public interface Photos extends Repo<Photo, Integer> { }",
        "@Table(\"f_nodes\") public record Node(@Id String name, @Nullable String parent, @Link(\"parent\") One<Node> above) { }",
        "public interface Nodes extends Repo<Node, String> { }",
        "@Table(\"f_pairs\") public record Pair(@Id long a, @Id String b) { public record Key(long a, String b) { } }",
        "public interface Pairs extends Repo<Pair, Pair.Key> { }",
        // the type says how it is kept
        "@As(OrderIdColumn.class) public record OrderId(UUID value) { }",
        "public class OrderIdColumn implements ColumnType<OrderId, UUID> { public UUID write(OrderId v) { return v.value(); } public OrderId read(UUID c) { return new OrderId(c); } }",
        "@As(MoneyColumn.class) public record Money(long cents) { }",
        "public class MoneyColumn implements ColumnType<Money, Long> { public Long write(Money v) { return v.cents(); } public Money read(Long c) { return new Money(c); } }",
        "public enum State { OPEN, CLOSED }",
        """
        public class StateColumn implements ColumnType<State, String> {
            public String write(State v) { return v.name().substring(0, 1); }
            public State read(String c) { return c.equals("O") ? State.OPEN : State.CLOSED; }
        }
        """,
        "public record Address(String street, Optional<String> extra, List<Integer> numbers) { }",
        """
        @Table("f_orders") public record Order(@Id OrderId id, Money price, Optional<Money> tip, @As(StateColumn.class) @Length(max = 1) State state,
                @Json Address address, @Json @Default("[]") List<String> tags, @Json Optional<Map<String, List<Address>>> more) { }
        """,
        "@Row public record Summary(OrderId id, Money price, @Json Address address, Optional<Money> tip) { }",
        """
        public interface People extends Repo<Person, UUID> {
            @Query("select * from f_people where email like :like order by email") long read(String like, Consumer<Person> row);
        }
        """,
        """
        public interface Notes extends Repo<Note, Long> {
            @Query("select title from f_notes order by id") void titles(Consumer<? super String> summerRow);
        }
        """,
        """
        public interface Streets extends Repo<Street, Long> {
            @Load({"city.country", "city.streets"}) @Query("select * from f_streets order by id") List<Street> deep();
            @Load("city") @Query("select * from f_streets order by id") void eachWithCity(Consumer<Street> row);
            @Load("city.country") @Override void each(Consumer<? super Street> row);
        }
        """,
        "public interface Cities extends Repo<City, Long> { @Load({\"streets.city.country\"}) @Override List<City> all(); }",
        "public interface Countries extends Repo<Country, String> { }",
        """
        public interface Orders extends Repo<Order, OrderId> {
            @Query("select * from f_orders where price > :least order by price") List<Order> above(Money least);
            @Query("select * from f_orders where id in (:ids) order by price") List<Order> some(Collection<OrderId> ids);
            @Query("select * from f_orders where id in (:ids) order by price") List<Order> any(Collection<? extends OrderId> ids);
            @Query("delete from f_orders where state not in (:keep)") int allBut(@As(StateColumn.class) Collection<? extends State> keep);
            @Query("select * from f_orders where price = :io or price = :AS_0") List<Order> named(Money io, Money AS_0);
            @Query("select state from f_orders where 1 = 0") Optional<String> type();
            @Query("select * from f_orders where :state is null or state = :state order by price") List<Order> in(@As(StateColumn.class) Optional<State> state);
            @Query("select price from f_orders order by price") List<Money> prices();
            @Query("select max(price) from f_orders") Money most();
            @Query("select id, price, address, tip from f_orders order by price") List<Summary> summaries();
            @Query("update f_orders set tags = :tags, address = :address where id = :id") int tag(OrderId id, @Json List<String> tags, @Json Address address);
        }
        """,
        """
        @Component public class Checks {
            private final People people; private final Notes notes; private final Streets streets; private final Cities cities;
            private final Countries countries; private final Orders orders; private final Photos photos; private final Nodes nodes; private final Pairs pairs; private final Db db; private final Pool pool;
            public Checks(People people, Notes notes, Streets streets, Cities cities, Countries countries, Orders orders, Photos photos, Nodes nodes, Pairs pairs, Db db, Pool pool) {
                this.nodes = nodes; this.pairs = pairs;
                this.photos = photos;
                this.people = people; this.notes = notes; this.streets = streets; this.cities = cities;
                this.countries = countries; this.orders = orders; this.db = db; this.pool = pool;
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
                db.sql("update f_nodes set parent = null").update();
                for (String t : List.of("f_nodes", "f_pairs", "f_photos", "f_orders", "f_notes", "f_people", "f_streets", "f_cities", "f_countries")) db.sql("delete from " + t).update();
            }

            private List<Note> many(int count) {
                List<Note> out = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    out.add(new Note(0, "n" + i, i % 3 == 0 ? null : "it's \\\\ a \\"test\\" \\\\n % \\ud83d\\ude00 ; -- :c1 ? " + i, i % 2 == 0 ? null : i));
                }
                return out;
            }

            public void manyNewRowsGetTheirOwnKeys() {
                List<Note> given = many(1203);
                List<Note> saved = notes.save(given);
                eq(1203L, notes.count());
                eq(1203L, saved.stream().map(Note::id).distinct().count());
                Map<Long, Note> there = new HashMap<>();
                for (Note n : notes.all()) there.put(n.id(), n);
                for (int i = 0; i < given.size(); i++) {
                    Note s = saved.get(i);
                    eq(given.get(i).title(), s.title());
                    eq(there.get(s.id()), s);
                    eq(given.get(i).body(), s.body());
                }
            }

            public void changedAndNewRowsTogether() {
                List<Note> first = notes.save(many(700));
                List<Note> mixed = new ArrayList<>();
                for (Note n : first) mixed.add(new Note(n.id(), n.title() + "!", null, 7));
                mixed.add(3, new Note(0, "new", null, null));
                mixed.add(new Note(1_000_000, "own key", null, null));
                List<Note> saved = notes.save(mixed);
                eq(702L, notes.count());
                eq("n5!", notes.find(first.get(5).id()).orElseThrow().title());
                eq("new", notes.find(saved.get(3).id()).orElseThrow().title());
                eq("own key", notes.find(1_000_000L).orElseThrow().title());
                eq(List.of(), notes.save(List.of()));
                List<Country> named = List.of(new Country("it", "Italia"), new Country("fr", "France"));
                countries.save(named);
                countries.save(List.of(new Country("de", "Deutschland"), new Country("it", "Italy")));
                eq(3L, countries.count());
                eq("Italy", countries.find("it").orElseThrow().name());
            }

            private List<Person> persons(int count) {
                List<Person> out = new ArrayList<>();
                for (int i = 0; i < count; i++) out.add(new Person("p" + (1000 + i) + "@x"));
                return out;
            }

            public void objectsAreFilledInAndTheirVersionsCounted() {
                List<Person> all = persons(520);
                List<Person> saved = people.save(all);
                for (int i = 0; i < all.size(); i++) {
                    if (saved.get(i) != all.get(i)) throw new AssertionError("another object");
                    eq(1L, all.get(i).getVersion()); eq(true, all.get(i).getId() != null && all.get(i).getCreatedAt() != null && all.get(i).getUpdatedAt() != null);
                }
                people.save(all);
                eq(2L, all.get(519).getVersion());
                eq(2L, people.find(all.get(519).getId()).orElseThrow().getVersion());
                eq(520L, people.count());
            }

            public void ifOneCannotBeSavedNoneIs() {
                Person there = people.save(new Person("p1510@x"));
                List<Person> all = persons(600);
                all.add(0, there);
                String said = thrown(() -> people.save(all));
                has("Duplicate", said);
                eq(1L, people.count());
                eq(1L, there.getVersion());
                eq(1L, people.find(there.getId()).orElseThrow().getVersion());
                for (Person p : all.subList(1, 601)) { eq(null, p.getId()); eq(0L, p.getVersion()); eq(null, p.getCreatedAt()); }
                all.remove(there);
                all.get(510).setEmail("free@x");
                people.save(all);
                eq(601L, people.count());
            }

            public void theValuesOfABatchAreNotInItsError() {
                people.save(new Person("secret-address@x"));
                String said = thrown(() -> people.save(List.of(new Person("other-secret@x"), new Person("secret-address@x"))));
                has("Duplicate", said);
                if (said.contains("other-secret")) throw new AssertionError(said);
            }

            public void aStaleOneInTheMiddleIsAConflict() {
                List<Person> all = people.save(persons(30));
                Person other = people.find(all.get(17).getId()).orElseThrow();
                people.save(other);
                has("Conflict", thrown(() -> people.save(all)));
                eq(1L, all.get(3).getVersion());
                eq(1L, people.find(all.get(3).getId()).orElseThrow().getVersion());
                people.delete(all.get(17).getId());
                has("deleted", thrown(() -> people.save(all)));
                all.remove(17);
                people.save(all);
                eq(2L, all.get(3).getVersion());
            }

            public void theSameObjectTwiceIsSavedTwice() {
                Person p = new Person("a@x");
                people.save(List.of(p, new Person("b@x"), p));
                eq(2L, people.count()); eq(2L, p.getVersion());
                countries.save(List.of(new Country("it", "one"), new Country("it", "two")));
                eq("two", countries.find("it").orElseThrow().name());
            }

            public void anOuterRollbackTakesManyBack() {
                List<Person> all = persons(40);
                has("no", thrown(() -> Transaction.run(() -> { people.save(all); eq(40L, people.count()); throw new IllegalStateException("no"); })));
                eq(null, all.get(20).getId()); eq(0L, all.get(20).getVersion());
                eq(0L, people.count());
                has("DataException", thrown(() -> Transaction.call(true, () -> people.save(all))));
                Transaction.run(() -> people.save(all));
                eq(40L, people.count());
            }

            public void rowsComeOneByOne() {
                notes.save(many(1203));
                List<String> titles = new ArrayList<>();
                notes.titles(titles::add);
                eq(1203, titles.size()); eq("n0", titles.getFirst()); eq("n1202", titles.getLast());
                List<Long> ids = new ArrayList<>();
                notes.each(n -> ids.add(n.id()));
                eq(ids.stream().sorted().toList(), ids);
                eq(1203, ids.size());
                people.save(persons(30));
                eq(10L, people.read("p101%", p -> eq(true, p.getEmail().startsWith("p101"))));
                eq(0L, people.read("none", p -> { throw new AssertionError(); }));
            }

            public void readingCanStopInTheMiddle() {
                notes.save(many(2000));
                for (int i = 0; i < 6; i++) {
                    int[] seen = {0};
                    has("enough", thrown(() -> notes.each(n -> { if (++seen[0] == 3) throw new IllegalStateException("enough"); })));
                    eq(3, seen[0]);
                    eq(2000L, notes.count());
                }
                has("enough", thrown(() -> Transaction.run(() -> notes.each(n -> { throw new IllegalStateException("enough"); }))));
                Transaction.run(() -> {
                    try { notes.each(n -> { throw new IllegalStateException("enough"); }); } catch (IllegalStateException expected) { }
                    eq(2000L, notes.count());
                });
            }

            public void otherWorkGoesOnWhileReading() {
                List<Note> all = notes.save(many(1100));
                String kind;
                try (var c = pool.getConnection()) { kind = c.getMetaData().getDriverName().toLowerCase(); } catch (java.sql.SQLException e) { throw new IllegalStateException(e); }
                int[] found = {0};
                notes.each(n -> { if (n.id() % 100 == 0) { eq(n, notes.find(n.id()).orElseThrow()); found[0]++; } });
                eq(true, found[0] > 5);
                Runnable write = () -> notes.each(n -> { if (n.title().endsWith("7")) notes.save(new Note(n.id(), n.title(), "seven", 0)); });
                if (kind.contains("sqlite")) has("@Tx", thrown(write)); else write.run();
                String inside = thrown(() -> Transaction.run(() -> notes.each(n -> { if (n.title().endsWith("7")) notes.save(new Note(n.id(), n.title(), "seven", 0)); })));
                if (kind.contains("mysql")) has("MySQL's driver", inside); else has("nothing was thrown", inside);
                eq(110L, db.sql("select count(*) from f_notes where body = 'seven'").one(Long.class));
            }

            private void map() {
                countries.save(List.of(new Country("it", "Italy"), new Country("fr", "France")));
                City rome = cities.save(new City(0, "Rome", "it", null, null));
                City paris = cities.save(new City(0, "Paris", "fr", null, null));
                List<Street> made = new ArrayList<>();
                for (int i = 0; i < 1100; i++) made.add(new Street(0, "s" + i, i % 2 == 0 ? rome.id() : paris.id(), null));
                streets.save(made);
            }

            public void relationsOfRelations() {
                map();
                List<Street> all = streets.deep();
                eq(1100, all.size());
                eq("Italy", all.get(0).city().get().country().get().name());
                eq("France", all.get(1).city().get().country().get().name());
                eq(550, all.get(1).city().get().streets().get().size());
                has("@Load", thrown(() -> all.get(1).city().get().streets().get().get(0).city().get()));
                eq("Italy", cities.all().get(0).streets().get().get(3).city().get().country().get().name());
                has("@Load", thrown(() -> cities.all().get(0).country().get()));
            }

            public void relationsOfRowsOneByOne() {
                map();
                Map<String, Integer> count = new TreeMap<>();
                streets.eachWithCity(s -> count.merge(s.city().get().name(), 1, Integer::sum));
                eq(Map.of("Rome", 550, "Paris", 550), count);
                int[] n = {0};
                streets.each(s -> { eq(n[0]++ % 2 == 0 ? "Italy" : "France", s.city().get().country().get().name()); });
                eq(1100, n[0]);
            }

            private Order order(long cents, State state) {
                return new Order(null, new Money(cents), Optional.empty(), state, new Address("Via \\\\ \\"Roma\\" 'è' \\ud83d\\ude00", Optional.empty(), List.of(1, 2)), List.of("a", "b"), Optional.empty());
            }

            public void ownTypesAndJsonComeBackAsTheyWere() {
                Order o = orders.save(order(150, State.OPEN));
                eq(true, o.id() != null);
                eq(o, orders.find(o.id()).orElseThrow());
                Order full = orders.save(new Order(o.id(), new Money(200), Optional.of(new Money(5)), State.CLOSED, new Address("x", Optional.of("y"), List.of()),
                        List.of(), Optional.of(Map.of("k", List.of(o.address())))));
                eq(full, orders.find(o.id()).orElseThrow());
                eq("C", db.sql("select state from f_orders").one(String.class));
                eq(200L, db.sql("select price from f_orders").one(Long.class));
                eq(1L, orders.count());
                List<Order> more = orders.save(List.of(order(1, State.OPEN), order(2, State.OPEN), full));
                eq(3L, orders.count());
                eq(more.get(1), orders.find(more.get(1).id()).orElseThrow());
                eq(true, orders.delete(o.id()));
                eq(2L, orders.count());
            }

            public void ownTypesInQueries() {
                List<Order> all = orders.save(List.of(order(100, State.OPEN), order(200, State.CLOSED), order(300, State.OPEN)));
                eq(List.of(all.get(1), all.get(2)), orders.above(new Money(100)));
                eq(List.of(all.get(0), all.get(2)), orders.some(List.of(all.get(2).id(), all.get(0).id())));
                eq(List.of(), orders.some(List.of()));
                eq(List.of(all.get(0), all.get(2)), orders.any(List.of(all.get(2).id(), all.get(0).id())));
                eq(2, orders.named(new Money(100), new Money(300)).size());
                eq(Optional.empty(), orders.type());
                eq(List.of(all.get(1)), orders.in(Optional.of(State.CLOSED)));
                eq(3, orders.in(Optional.empty()).size());
                eq(List.of(new Money(100), new Money(200), new Money(300)), orders.prices());
                eq(new Money(300), orders.most());
                eq(new Summary(all.get(0).id(), new Money(100), all.get(0).address(), Optional.empty()), orders.summaries().get(0));
                eq(1, orders.tag(all.get(0).id(), List.of("è", "\\"q\\""), new Address("new", Optional.empty(), List.of(9))));
                eq(List.of("è", "\\"q\\""), orders.find(all.get(0).id()).orElseThrow().tags());
                eq("new", orders.find(all.get(0).id()).orElseThrow().address().street());
                eq(1, orders.allBut(List.of(State.OPEN)));      // bound as "OPEN" it would delete all of them
                eq(2L, orders.count());
            }

            public void jsonWrittenByAnotherVersion() {
                Order o = orders.save(order(1, State.OPEN));
                String[] json = {"{\\"street\\":\\"s\\",\\"numbers\\":[1],\\"gone\\":{\\"x\\":1}}", "[\\"hidden value\\"]"};
                String cast = db.sql("select 1").one(Long.class) == 1 && isPostgres() ? "cast(:j as jsonb)" : ":j";
                db.sql("update f_orders set address = " + cast).bind("j", json[0]).update();
                eq("s", orders.find(o.id()).orElseThrow().address().street());
                db.sql("update f_orders set address = " + cast).bind("j", json[1]).update();
                String said = thrown(() -> orders.find(o.id()));
                has("t.Address", said);
                if (said.contains("hidden")) throw new AssertionError(said);
            }

            private boolean isPostgres() {
                try (var c = pool.getConnection()) { return c.getMetaData().getDatabaseProductName().equals("PostgreSQL"); } catch (java.sql.SQLException e) { throw new IllegalStateException(e); }
            }

            public long saveOne() { return notes.save(new Note(0, "one", null, null)).id(); }

            public void bytesOfAnySizeAndCountedIntKeys() {
                byte[] data = new byte[3_000_000];
                new Random(1).nextBytes(data);
                Photo one = photos.save(new Photo(0, data, Optional.empty()));
                eq(true, one.id() > 0);
                List<Photo> more = photos.save(List.of(new Photo(0, new byte[0], Optional.of(new byte[] {0, -1, 39, 92})), new Photo(0, data, Optional.empty())));
                eq(true, Arrays.equals(data, photos.find(one.id()).orElseThrow().data()));
                eq(true, photos.find(one.id()).orElseThrow().small().isEmpty());
                Photo small = photos.find(more.get(0).id()).orElseThrow();
                eq(0, small.data().length);
                eq("[0, -1, 39, 92]", Arrays.toString(small.small().orElseThrow()));
                eq(3L, photos.count());
            }

            private String kind() {
                try (var c = pool.getConnection()) { return c.getMetaData().getDriverName().toLowerCase(); } catch (java.sql.SQLException e) { throw new IllegalStateException(e); }
            }

            private static Node node(String name, String parent) { return new Node(name, parent, null); }

            public void aRowMayPointToOneBeforeIt() {
                nodes.save(node("child", null));
                nodes.save(List.of(node("top", null), node("child", "top"), node("leaf", "child"), node("top", null), node("leaf2", "leaf")).subList(0, 3));
                eq("top", nodes.find("child").orElseThrow().parent());
                nodes.save(List.of(node("a", null), node("b", "a"), node("child", "b"), node("c", "child"), node("top", "c")));
                eq("c", nodes.find("top").orElseThrow().parent());
                eq(6L, nodes.count());
                has("BrokenLink", thrown(() -> nodes.save(List.of(node("x", null), node("y", "nobody")))));
                eq(6L, nodes.count());
            }

            public void aTableOfNothingButKeys() {
                List<Pair> all = new ArrayList<>();
                for (int i = 0; i < 730; i++) all.add(new Pair(i, "p" + i % 7));
                pairs.save(all.subList(100, 350));
                eq(all, pairs.save(all));
                eq(730L, pairs.count());
                eq(all, pairs.save(all));
                eq(730L, pairs.count());
            }

            public void manyLargeRows() {
                List<Note> large = new ArrayList<>();
                for (int i = 0; i < 90; i++) large.add(new Note(0, "large" + i, (i + "-").repeat(60_000), i));
                List<Note> saved = notes.save(large);
                eq(90L, notes.count());
                eq(large.get(77).body(), notes.find(saved.get(77).id()).orElseThrow().body());
                if (!kind().contains("mysql")) return;      // together more than the 64 MB that its server takes in one statement
                List<Photo> photo = new ArrayList<>();
                for (int i = 0; i < 24; i++) photo.add(new Photo(0, new byte[3_000_000], Optional.empty()));
                eq(24L, photos.save(photo).stream().map(Photo::id).distinct().count());
            }

            public void rowsAddedWhileReadingAreNotRead() {
                notes.save(many(1000));
                Runnable copy = () -> Transaction.run(() -> eq(1000L, db.sql("select * from f_notes order by id; ").each(Note.class,
                        n -> { if (notes.save(new Note(0, n.title() + " copy", n.body(), n.rank())).title().endsWith("copy copy")) throw new AssertionError("its own rows"); })));
                if (kind().contains("mysql")) has("MySQL's driver", thrown(copy));
                else { copy.run(); eq(2000L, notes.count()); eq(1000L, db.sql("select count(*) from f_notes where title like '% copy'").one(Long.class)); }
            }

            public void relationsAreLoadedOnTheReadingConnection() {
                map();
                boolean one = !kind().contains("mysql") && !kind().contains("mariadb");
                Runnable all = () -> { int[] most = {0}; int before = pool.inUse(); streets.each(s -> most[0] = Math.max(most[0], pool.inUse())); eq(1, most[0] - before); };
                all.run();
                if (kind().contains("mysql")) has("cannot load relations", thrown(() -> Transaction.run(() -> streets.each(s -> { }))));
                else Transaction.run(() -> { int[] n = {0}; streets.each(s -> { eq(true, s.city().get().country().get() != null); n[0]++; }); eq(1100, n[0]); });
                if (!one) return;
                List<java.sql.Connection> others = new ArrayList<>();
                try {
                    for (int i = 0; i < 3; i++) others.add(pool.getConnection());       // one of four is left
                    all.run();
                } catch (java.sql.SQLException e) {
                    throw new IllegalStateException(e);
                } finally {
                    for (var c : others) try { c.close(); } catch (java.sql.SQLException e) { throw new IllegalStateException(e); }
                }
            }

            public void aStoppedStatementChangesNothing() {
                if (kind().contains("mysql") || kind().contains("h2")) return;      // they have no returning
                notes.save(many(20));
                has("enough", thrown(() -> db.sql("delete from f_notes returning id").each(Long.class, id -> { throw new IllegalStateException("enough"); })));
                eq(20L, notes.count());
                has("more than one", thrown(() -> db.sql("delete from f_notes returning id").one(Long.class)));
                eq(20L, notes.count());
                has("returns no rows", thrown(() -> db.sql("delete from f_notes").list(Long.class)));
                eq(20L, notes.count());
                eq(20, db.sql("delete from f_notes returning id").list(Long.class).size());
                eq(0L, notes.count());
            }

            public void aBrokenLinkHasItsOwnError() {
                has("BrokenLink", thrown(() -> cities.save(new City(0, "Nowhere", "xx", null, null))));
                has("BrokenLink", thrown(() -> cities.save(List.of(new City(0, "Nowhere", "xx", null, null), new City(0, "N", "yy", null, null)))));
                map();
                has("BrokenLink", thrown(() -> countries.delete("it")));
                has("BrokenLink", thrown(() -> db.sql("update f_cities set country_code = 'zz'").update()));
                has("Duplicate", thrown(() -> notes.save(List.of(new Note(0, "t", null, null), new Note(0, "t", null, null)))));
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
        if (!RUNNING.containsKey(kind)) RUNNING.put(kind, start(shop, url(kind, shared), "apply"));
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

    /** The second start, in check mode, has nothing to change: the columns are what the record says. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void theSchemaIsStable(String kind) throws Exception {
        String url = url(kind, dir);
        Compile c = compile(dir, SHOP).expectSuccess();
        start(c, url, "apply").close();
        start(c, url, "check").close();
        try (Container app = start(c, url, "check")) {
            assertEquals(0L, app.get(Db.class).sql("select count(*) from f_orders").one(Long.class));
        }
    }

    /** SQLite says that it could not save only when the statement ends. */
    @Test void aSaveThatDidNotHappenIsNotReported() throws Exception {
        Compile c = compile(dir, SHOP).expectSuccess();
        try (Container app = start(c, "jdbc:sqlite:" + dir.resolve("busy.db") + "?busy_timeout=300", "apply")) {
            Object checks = app.get(c.type("t.Checks"));
            Db db = app.get(Db.class);
            var reading = new java.util.concurrent.CountDownLatch(1);
            var saved = new java.util.concurrent.CountDownLatch(1);
            db.sql("insert into f_countries (code, name) values ('a', 'a')").update();
            Thread reader = Thread.ofVirtual().start(() -> db.sql("select code from f_countries").each(String.class, x -> {
                reading.countDown();
                try { saved.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }));
            reading.await();
            String said;
            try {
                said = "saved as " + checks.getClass().getMethod("saveOne").invoke(checks);
            } catch (InvocationTargetException e) {
                said = String.valueOf(e.getCause());
            } finally {
                saved.countDown();
                reader.join();
            }
            assertTrue(said.contains("BUSY"), said);
        }
    }

    /** The inner reading must not hide the outer one: MySQL's driver would wait for ever. */
    @Test void readingInTwoDatabases() throws Exception {
        for (String kind : List.of("h2", "mysql", "mariadb", "postgres")) {
            if (!kind.equals("h2") && TestDb.server(kind) == null) continue;
            String user = kind.equals("h2") ? "sa" : "";
            try (Pool a = Pool.of(kind.equals("h2") ? "jdbc:h2:mem:two" : TestDb.server(kind), user, "", 2);
                 Pool b = Pool.of("jdbc:h2:mem:other", "sa", "", 2)) {
                Db one = Db.of(a);
                Db two = Db.of(b);
                String rows = "select 1 as n union all select 2 union all select 3";
                Runnable all = () -> io.github.b077as.summer.data.Transaction.run(() -> one.sql(rows).each(Long.class,
                        x -> two.sql(rows).each(Long.class, y -> one.sql("select 1").one(Long.class))));
                Runnable nested = () -> org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(20), all::run);
                if (kind.equals("mysql")) {
                    var e = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, nested::run);
                    assertTrue(e.getMessage().contains("MySQL's driver"), e.toString());
                } else {
                    nested.run();
                }
                assertEquals(0, a.inUse() + b.inUse());
            }
        }
    }

    private void refused(String part, String... sources) throws Exception {
        String[] all = new String[sources.length + 1];
        all[0] = MAIN;
        System.arraycopy(sources, 0, all, 1, sources.length);
        Compile c = compile(dir, all);
        assertFalse(c.ok, "it compiled, without: " + part);
        String errors = c.errors();
        assertTrue(errors.contains(part), part + " is not in: " + errors);
    }

    private static final String USES = "@Component public class Uses { public Uses(Used used) { } }";

    @Test void whatTheBuildRefuses() throws Exception {
        String money = "public record Money(long cents) { }";
        String column = "public class MoneyColumn implements ColumnType<Money, Long> { public Long write(Money v) { return v.cents(); } public Money read(Long c) { return new Money(c); } }";
        refused("@As one of your own", money, "@Table public record Thing(@Id long id, Money price) { }");
        refused("keeps a t.Money", money, column, "@Table public record Thing(@Id long id, @As(MoneyColumn.class) String price) { }");
        refused("public class with a public constructor", money, column.replace("public class", "class"), "@Table public record Thing(@Id long id, @As(MoneyColumn.class) Money price) { }");
        refused("public class with a public constructor", money, column.replace("{ public Long", "{ public MoneyColumn(int x) { } public Long"),
                "@Table public record Thing(@Id long id, @As(MoneyColumn.class) Money price) { }");
        refused("without ?", "@Table public record Thing(@Id long id, @Json List<?> any) { }");
        refused("cannot be @Unique", "@Table public record Thing(@Id long id, @Unique @Json List<String> any) { }");
        refused("never null", "@Table public record Thing(@Id @Json List<String> id) { }");
        refused("not both", money, column, "@Table public record Thing(@Id long id, @Json @As(MoneyColumn.class) Money price) { }");
        String city = "@Table public record City(@Id long id, String name) { }";
        String street = "@Table public record Street(@Id long id, long cityId, @Link(\"cityId\") One<City> city) { }";
        refused("City has no relation country", city, street, "public interface Used extends Repo<Street, Long> { @Load(\"city.country\") @Override List<Street> all(); }", USES);
        refused("City has no relation ", city, street, "public interface Used extends Repo<Street, Long> { @Load(\"city.\") @Override List<Street> all(); }", USES);
        refused("hands its rows to a Consumer", city, "public interface Used extends Repo<City, Long> { @Query(\"select * from city\") List<City> x(Consumer<City> row); }", USES);
        refused("hands its rows to a Consumer", city, "public interface Used extends Repo<City, Long> { @Query(\"delete from city\") void x(Consumer<City> row); }", USES);
        String thing = "@Table public record Thing(@Id long id, Money price) { }";
        String used = "public interface Used extends Repo<Thing, Long> { ";
        String kept = "@As(MoneyColumn.class) " + money;
        String get = "@Query(\"select * from thing where price in (:m)\") List<Thing> x(";
        refused("take a Collection", kept, column, thing, used + get + "Money... m); }", USES);
        refused("take a Collection", kept, column, thing, used + get + "Iterable<Money> m); }", USES);
        refused("Optional list", kept, column, thing, used + get + "Optional<List<Money>> m); }", USES);
        refused("no column is a t.Money", money, "@Table public record Thing(@Id long id, long price) { }", used + get + "Money m); }", USES);
        refused("no column is a t.Money", money, "@Table public record Thing(@Id long id, long price) { }", used + get + "Collection<Money> m); }", USES);
        refused("one Consumer", kept, column, thing, used + "@Query(\"select * from thing\") void x(Consumer<Thing> a, Consumer<Thing> b); }", USES);
        refused("find needs @Query", kept, column, thing, used + "Optional<Thing> find(String name); }", USES);
        refused("cannot have its own <T>", kept, column, thing, used + "@Query(\"select * from thing where price = :m\") <T extends Money> List<Thing> x(T m); }", USES);
        refused("say what is in it", kept, column, thing, used + "@SuppressWarnings(\"rawtypes\") @Query(\"select * from thing\") List x(); }", USES);
        String state = "public enum State { OPEN }";
        String stateColumn = "public class StateColumn implements ColumnType<State, String> { public String write(State v) { return \"O\"; } public State read(String c) { return State.OPEN; } }";
        String open = "@Table public record Thing(@Id long id, @As(StateColumn.class) State state) { }";
        refused("in its own way", state, stateColumn, open, used + "@Query(\"select * from thing where state = :s\") List<Thing> x(State s); }", USES);
        refused("in its own way", state, stateColumn, open, used + "@Query(\"select state from thing\") List<State> x(); }", USES);
        refused("which is private", "@Table public record Thing(@Id long id, @Json Inner inner) { private record Inner(int a) { } }");
        refused("relations would not come back", city, street, "@Table public record Thing(@Id long id, @Json List<Street> streets) { }");
        refused("cannot be @Unique or have an @Index", "@Index(\"any\") @Table public record Thing(@Id long id, @Json List<String> any) { }");
        refused("on a parameter is for a @Query", "public class Plain { public void x(@Json List<String> any) { } }");
        refused("no column is one", "public class C implements ColumnType<String, List<String>> { public List<String> write(String v) { return List.of(v); } public String read(List<String> c) { return \"\"; } }",
                "@Table public record Thing(@Id long id, @As(C.class) String s) { }");
        refused("Consumer is given", city, "public interface Used extends Repo<City, Long> { @Query(\"select * from city\") void x(Consumer<Object> row); }", USES);
    }
}
