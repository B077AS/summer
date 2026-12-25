package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.Many;
import io.github.b077as.summer.data.One;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Entities, repositories, relations, transactions and the schema, on every database. */
class EntityTest {
    @TempDir Path dir;

    private static final String DATA = "import io.github.b077as.summer.data.*; import lombok.*; import java.util.UUID; "
            + "import java.time.*; import io.github.b077as.summer.core.Default; import io.github.b077as.summer.core.Page; "
            + "import io.github.b077as.summer.core.PageRequest; ";

    private String url(String kind) throws Exception {
        if (kind.equals("h2")) return "jdbc:h2:mem:e" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE";
        if (kind.equals("sqlite")) return "jdbc:sqlite:" + dir.resolve(System.nanoTime() + ".db");
        String real = TestDb.server(kind);
        Assumptions.assumeTrue(real != null, "no " + kind + " given");
        try (Connection c = DriverManager.getConnection(real); Statement s = c.createStatement()) {
            s.execute("drop table if exists room_members, messages, rooms, users, tags, summer_schema, summer_changes cascade");
        }
        return real;
    }

    private Compile compile(String... bodies) throws Exception {
        String[] sources = new String[bodies.length];
        // the harness puts the package and its own imports first, so more imports may follow
        for (int i = 0; i < bodies.length; i++) sources[i] = DATA + bodies[i];
        return new Compile(dir.resolve("c" + System.nanoTime())).withLombok().sources("t", sources);
    }

    private Summer start(Compile c, String url, String mode, String... more) throws Exception {
        var builder = c.app("t.MainWiring").property("db.url", url).property("db.schema", mode)
                .property("db.pending", c.out.resolve("pending.sql").toString()).property("db.changes", c.out.resolve("changes").toString());
        for (int i = 0; i < more.length; i += 2) builder.property(more[i], more[i + 1]);
        return new Summer(builder.start());
    }

    private record Summer(Container app) implements AutoCloseable {
        void run(Compile c, String type) throws Exception {
            ((Runnable) app.get(c.type(type))).run();
        }

        @Override public void close() { app.close(); }
    }

    private Compile chat() throws Exception {
        return compile(
                "@App @Use(Database.class) public class Main { }",
                "public enum Role { USER, ADMIN }",
                "public enum Status { OFFLINE, ONLINE }",
                """
                @Data @Builder @NoArgsConstructor @AllArgsConstructor @Table("users")
                public class User {
                    @Id private UUID userId;
                    @Unique @Length(max = 32) private String username;
                    private String password;
                    @Builder.Default private Role role = Role.USER;
                    @Nullable private String avatarFilename;
                    @Index @Default("OFFLINE") private Status status;
                    @Created private LocalDateTime createdAt;
                    @Updated private LocalDateTime updatedAt;
                    @Version private long version;
                    @Link("userId") private Many<RoomMember> memberships;
                }
                """,
                """
                @Table("rooms") public record Room(@Id long id, String name, Optional<String> topic,
                        @Link("roomId") Many<Message> messages) { }
                """,
                """
                @Table("messages") public record Message(@Id long id, long roomId, UUID authorId, @Text String body, @Created Instant sentAt,
                        @Link(value = "roomId", onDelete = OnDelete.CASCADE) One<Room> room, @Link("authorId") One<User> author) {
                    static Message of(Room room, User author, String body) {
                        return new Message(0, room.id(), author.getUserId(), body, null, null, null);
                    }
                }
                """,
                """
                @Data @NoArgsConstructor @AllArgsConstructor @Table("room_members")
                public class RoomMember {
                    public record Key(long roomId, UUID userId) { }
                    @Id private long roomId;
                    @Id private UUID userId;
                    private boolean muted;
                    @Link(value = "roomId", onDelete = OnDelete.CASCADE) private One<Room> room;
                    @Link("userId") private One<User> user;
                }
                """,
                """
                public interface Users extends Repo<User, UUID> {
                    record NameAndRole(String username, Role role) { }

                    @Load("memberships") @Override Optional<User> find(UUID id);

                    @Query("select * from users where username = :username")
                    Optional<User> byName(String username);

                    @Query("update users set status = :status where user_id = :id")
                    int setStatus(UUID id, Status status);

                    @Query("select username from users where role in (:roles) order by username")
                    List<String> names(List<Role> roles);

                    @Query("select username, role from users order by username")
                    List<NameAndRole> directory();

                    @Query("select * from users where username like :like order by username")
                    Page<User> search(String like, PageRequest page);

                    @Query("select count(*) from users")
                    long total();

                    @Query("select status from users where username = :username")
                    Status statusOf(String username);
                }
                """,
                "public interface Rooms extends Repo<Room, Long> { }",
                """
                public interface Messages extends Repo<Message, Long> {
                    @Load({"room", "author"})
                    @Query("select * from messages where room_id = :roomId order by id")
                    List<Message> inRoom(long roomId);
                }
                """,
                "public interface Members extends Repo<RoomMember, RoomMember.Key> { }",
                """
                @Component public class Posting {
                    private final Rooms rooms;
                    private final Messages messages;
                    final List<String> sent = new ArrayList<>();

                    public Posting(Rooms rooms, Messages messages) { this.rooms = rooms; this.messages = messages; }

                    @Tx public Room open(String name, User author) {
                        Room room = rooms.save(new Room(0, name, Optional.empty(), null));
                        messages.save(Message.of(room, author, "hello"));
                        Transaction.afterCommit(() -> sent.add(name));
                        return room;
                    }

                    /** Calls its own @Tx method: the subclass still sees it. */
                    public Room viaSelf(String name, User author) { return open(name, author); }

                    @Tx public void openAndFail(String name, User author) throws java.io.IOException {
                        open(name, author);
                        throw new java.io.IOException("after the writes");
                    }

                    @Tx public void swallow(String name, User author) {
                        try {
                            openAndFail(name, author);
                        } catch (Exception ignored) {
                        }
                    }
                }
                """,
                """
                @Component public class Scenario implements Runnable {
                    private final Users users;
                    private final Rooms rooms;
                    private final Messages messages;
                    private final Members members;
                    private final Posting posting;
                    private final Db db;

                    public Scenario(Users users, Rooms rooms, Messages messages, Members members, Posting posting, Db db) {
                        this.users = users; this.rooms = rooms; this.messages = messages; this.members = members;
                        this.posting = posting; this.db = db;
                    }

                    static void eq(Object expected, Object actual) {
                        if (!Objects.equals(expected, actual)) throw new AssertionError("expected " + expected + ", got " + actual);
                    }

                    static String thrown(Runnable r) {
                        try {
                            r.run();
                        } catch (RuntimeException e) {
                            return e.getClass().getSimpleName() + ": " + e.getMessage();
                        } catch (Throwable e) {
                            return e.getClass().getSimpleName() + ": " + e.getMessage();
                        }
                        throw new AssertionError("nothing was thrown");
                    }

                    static void has(String part, String text) {
                        if (!text.contains(part)) throw new AssertionError(part + " is not in " + text);
                    }

                    public void run() {
                        User ann = users.save(User.builder().username("ann").password("x").status(Status.OFFLINE).build());
                        eq(true, ann.getUserId() != null && ann.getCreatedAt() != null && ann.getUpdatedAt() != null);
                        eq(1L, ann.getVersion());
                        User read = users.byName("ann").orElseThrow();
                        eq(ann.getCreatedAt(), read.getCreatedAt());
                        eq(Role.USER, read.getRole());
                        eq(null, read.getAvatarFilename());
                        has("@Load(\\"memberships\\")", thrown(() -> read.getMemberships().get()));
                        eq(ann.getUserId(), users.find(ann.getUserId()).orElseThrow().getUserId());

                        User stale = users.byName("ann").orElseThrow();
                        read.setRole(Role.ADMIN);
                        users.save(read);
                        eq(2L, read.getVersion());
                        eq(ann.getCreatedAt(), users.byName("ann").orElseThrow().getCreatedAt());
                        has("Conflict", thrown(() -> users.save(stale)));
                        has("Duplicate", thrown(() -> users.save(User.builder().username("ann").password("y").status(Status.ONLINE).build())));

                        User bob = users.save(User.builder().username("bob").password("x").status(Status.ONLINE).build());
                        eq(1, users.setStatus(bob.getUserId(), Status.OFFLINE));
                        eq(Status.OFFLINE, users.statusOf("bob"));
                        eq(List.of("ann", "bob"), users.names(List.of(Role.ADMIN, Role.USER)));
                        eq("NameAndRole[username=ann, role=ADMIN]", users.directory().getFirst().toString());
                        Page<User> second = users.search("%", new PageRequest(2, 1));
                        eq("bob 2 2", second.items().getFirst().getUsername() + " " + second.number() + " " + second.total());
                        eq(2L, users.total());
                        eq(2L, users.count());
                        eq(2, users.all(new PageRequest(1, 10)).items().size());

                        // records with a counted key
                        Room lobby = rooms.save(new Room(0, "lobby", Optional.of("all"), null));
                        eq(true, lobby.id() > 0);
                        rooms.save(new Room(lobby.id(), "hall", Optional.empty(), null));
                        eq("hall", rooms.find(lobby.id()).orElseThrow().name());
                        Message first = messages.save(Message.of(lobby, ann, "one"));
                        messages.save(Message.of(lobby, bob, "two"));
                        eq(true, first.sentAt() != null);
                        List<Message> found = messages.inRoom(lobby.id());
                        eq(List.of("ann", "bob"), found.stream().map(m -> m.author().get().getUsername()).toList());
                        eq("hall", found.getFirst().room().get().name());
                        eq(false, messages.find(first.id()).orElseThrow().room().loaded());

                        // composite keys
                        members.save(new RoomMember(lobby.id(), ann.getUserId(), false, null, null));
                        members.save(new RoomMember(lobby.id(), ann.getUserId(), true, null, null));
                        eq(1L, members.count());
                        var key = new RoomMember.Key(lobby.id(), ann.getUserId());
                        eq(true, members.find(key).orElseThrow().isMuted());
                        eq(1, users.find(ann.getUserId()).orElseThrow().getMemberships().get().size());

                        // the database keeps the relations
                        has("BrokenLink", thrown(() -> users.delete(ann.getUserId())));
                        eq(true, rooms.delete(lobby.id()));
                        eq(false, rooms.delete(lobby.id()));
                        eq(0L, messages.count());
                        eq(0L, members.count());

                        // transactions
                        Room kept = posting.viaSelf("kept", ann);
                        eq(List.of("kept"), posting.sent);
                        has("after the writes", thrown(() -> {
                            try {
                                posting.openAndFail("lost", ann);
                            } catch (java.io.IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        }));
                        has("a transaction inside this one failed", thrown(() -> posting.swallow("swallowed", ann)));
                        eq(1L, rooms.count());
                        eq(1L, messages.count());
                        eq(List.of("kept"), posting.sent);
                        Transaction.run(() -> {
                            // before the outer one writes: SQLite has a single writer
                            Transaction.separately(() -> rooms.save(new Room(0, "own", Optional.empty(), null)));
                            rooms.save(new Room(0, "outer", Optional.empty(), null));
                        });
                        eq(3L, rooms.count());
                        eq("hello", messages.inRoom(kept.id()).getFirst().body());
                    }
                }
                """).expectSuccess();
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void entitiesRepositoriesRelationsAndTransactions(String kind) throws Exception {
        String url = url(kind);
        Compile c = chat();
        // check is the default: nothing is touched and the statements are written down
        var refused = assertThrows(Exception.class, () -> start(c, url, "check"));
        assertTrue(deep(refused).contains("db.schema=apply"), deep(refused));
        assertTrue(Files.readString(c.out.resolve("pending.sql")).contains("create table \"users\""));
        try (var app = start(c, url, "apply")) {
            app.run(c, "t.Scenario");
        }
        try (var app = start(c, url, "check")) {          // nothing left to do
            assertTrue(app.app() != null);
        }
    }

    private static String deep(Throwable e) {
        StringBuilder out = new StringBuilder();
        for (; e != null; e = e.getCause()) out.append(e.getMessage()).append('\n');
        return out.toString();
    }

    private Compile version(String... types) throws Exception {
        String[] all = new String[types.length + 2];
        all[0] = "@App @Use(Database.class) public class Main { }";
        all[1] = """
                @Component public class Sql implements Runnable {
                    private final Db db;
                    @Config("test.sql") private final String unused;
                    public Sql(Db db, @Config("test.sql") @Default("select 1") String sql) { this.db = db; this.unused = sql; }
                    public void run() {
                        for (String s : unused.split(";")) {
                            String[] parts = s.split("=>");
                            if (parts.length == 1) db.sql(s).update();
                            else {
                                String got = db.sql(parts[0]).one(String.class);
                                if (!got.equals(parts[1].strip())) throw new AssertionError(parts[0] + " gave " + got);
                            }
                        }
                    }
                }
                """.replace("@Config(\"test.sql\") private final String unused;", "private final String unused;");
        System.arraycopy(types, 0, all, 2, types.length);
        return compile(all).expectSuccess();
    }

    private void sql(Compile c, String url, String mode, String statements, String... more) throws Exception {
        String[] all = java.util.Arrays.copyOf(more, more.length + 2);
        all[more.length] = "test.sql";
        all[more.length + 1] = statements;
        try (var app = start(c, url, mode, all)) {
            app.run(c, "t.Sql");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void theSchemaFollowsTheClassesAndKeepsTheData(String kind) throws Exception {
        String url = url(kind);
        String text = kind.equals("mysql") || kind.equals("mariadb") ? "char(5)" : "varchar(5)";
        Compile one = version(
                "public enum State { NEW, DONE, GONE }",
                """
                @Table("users") public record User(@Id long id, @Length(max = 10) String name, String nick, State state, int size) { }
                """,
                "@Table(\"tags\") public record Tag(@Id long id, String label) { }");
        sql(one, url, "apply", "insert into users (name, nick, state, size) values ('ann', 'a', 'DONE', 3);"
                + "insert into users (name, nick, state, size) values ('bob', 'b', 'NEW', 4);insert into tags (label) values ('x')");

        // a removed constant that rows still use stops everything
        Compile wrong = version("public enum State { NEW, GONE }",
                "@Table(\"users\") public record User(@Id long id, @Length(max = 10) String name, String nick, State state, int size) { }",
                "@Table(\"tags\") public record Tag(@Id long id, String label) { }");
        var refused = assertThrows(Exception.class, () -> start(wrong, url, "apply"));
        assertTrue(deep(refused).contains("@Was(\"DONE\")"), deep(refused));

        // and so does a required column with nothing to put in it
        Compile required = version("public enum State { NEW, DONE, GONE }",
                "@Table(\"users\") public record User(@Id long id, @Length(max = 10) String name, String nick, State state, int size, String email) { }",
                "@Table(\"tags\") public record Tag(@Id long id, String label) { }");
        refused = assertThrows(Exception.class, () -> start(required, url, "apply"));
        assertTrue(deep(refused).contains("give it a @Default"), deep(refused));

        Compile two = version("public enum State { NEW, @Was(\"DONE\") FINISHED, ARCHIVED }",
                """
                @Table("users") public record User(@Id long id, @Length(max = 40) @Unique String name, @Was("nick") String alias,
                        State state, long size, @Default("none") String email, @Nullable Integer age) { }
                """);
        Files.createDirectories(two.out.resolve("changes"));
        Files.writeString(two.out.resolve("changes/0001-age.sql"), "-- once; with a semicolon in the comment\nupdate users set age = 20;\n");
        sql(two, url, "apply", "select state from users where name = 'ann' => FINISHED;select alias from users where name = 'bob' => b;"
                + "select email from users where name = 'bob' => none;select cast(age as " + text + ") from users where name = 'ann' => 20;"
                // the removed field's table is still there
                + "select label from tags => x;"
                + "insert into users (name, alias, state, size) values ('a much longer name', 'c', 'ARCHIVED', 1);"
                + "update users set age = 21 where name = 'ann'");
        // a change file runs once
        sql(two, url, "check", "select cast(age as " + text + ") from users where name = 'ann' => 21");

        // dropping is asked for
        Compile three = version("public enum State { NEW, FINISHED, ARCHIVED }",
                "@Table(\"users\") public record User(@Id long id, @Length(max = 40) @Unique String name, State state, long size) { }");
        sql(three, url, "apply", "select alias from users where name = 'bob' => b;insert into users (name, state, size) values ('d', 'NEW', 1)");
        sql(three, url, "apply", "select name from users where id = 1 => ann", "db.schema-drop", "true");
        var gone = assertThrows(Exception.class, () -> sql(three, url, "apply", "select alias from users where name = 'bob' => b"));
        assertTrue(deep(gone).toLowerCase().contains("alias"), deep(gone));
        assertThrows(Exception.class, () -> sql(three, url, "apply", "select label from tags => x"));
    }

    /** SQLite changes a column by making the table anew. What others added to it, by hand or in a change file, is not Summer's to drop. */
    @ParameterizedTest @ValueSource(strings = {"false", "true"})
    void whatOthersAddedToASqliteTableOutlivesARebuild(String drop) throws Exception {
        String url = url("sqlite");
        Compile one = version("@Table(\"things\") public record Thing(@Id long id, @Nullable String name, @Nullable String gone) { }");
        sql(one, url, "apply", "create table log (x text);create view names as select name from things;"
                + "alter table things add column extra text;alter table things add column kind text default (lower('ABC'));"
                + "create index by_gone on things (gone);create unique index one_name on things (name) where name <> 'name';"
                + "insert into things (name, extra) values ('ann', 'precious'), (null, null)");
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("create trigger noted after insert on things begin insert into log values (new.name); end");
        }
        Compile two = version("@Table(\"stuff\") @Was(\"things\") public record Thing(@Id long id, @Was(\"name\") String title) { }");
        Files.createDirectories(two.out.resolve("changes"));
        Files.writeString(two.out.resolve("changes/0001-names.sql"), "update stuff set title = 'none' where title is null;create index by_extra on stuff (extra);");
        sql(two, url, "apply", "select extra || kind from stuff where title = 'ann' => preciousabc;"
                + "select group_concat(name) from (select name from sqlite_master where type in ('index', 'trigger') and name not like 'by_gone' and sql is not null order by name) => by_extra,noted,one_name;"
                + "select count(*) from names => 2;"
                + "select sql like '%(title) where title <> ''name''%' from sqlite_master where name = 'one_name' => 1;"
                + "insert into stuff (title) values ('bob');select x from log => bob", "db.schema-drop", drop);
    }

    @Test void aWithThatReplacesCountsItsRows() throws Exception {
        Compile c = version("@Table(\"things\") public record Thing(@Id long id, String name) { }",
                "public interface Things extends Repo<Thing, Long> { @Query(\"with a as (select :id as id) insert or replace into things (id, name) select id, 'x' from a\") int put(long id); }",
                "@Component public class Puts implements Runnable { private final Things things; public Puts(Things things) { this.things = things; } "
                        + "public void run() { if (things.put(1) + things.put(1) != 2 || things.count() != 1) throw new AssertionError(); } }");
        try (var app = start(c, url("sqlite"), "apply")) {
            app.run(c, "t.Puts");
        }
    }

    /** The driver takes the schema's name for a pattern: "a_b" is "axb" too, and the tables there are not ours. */
    @Test void tablesOfASchemaWithAlmostTheSameNameAreNotOurs() throws Exception {
        String url = url("h2") + ";INIT=create schema if not exists a_b\\;create schema if not exists axb\\;"
                + "create table if not exists axb.things (id bigint)\\;set schema a_b";
        Compile one = version("@Table(\"things\") public record Thing(@Id long id, String name) { }");
        sql(one, url, "apply", "insert into things (name) values ('ann');select name from things => ann");
    }

    @Test void removingAnOptionalFieldNeedsNoStatementsAndJsonShowsWhatWasLoaded() throws Exception {
        String url = url("h2");
        try (var app = start(version("@Table(\"users\") public record User(@Id long id, @Nullable String nick) { }"), url, "apply")) {
            assertTrue(app.app() != null);
        }
        try (var app = start(version("@Table(\"users\") public record User(@Id long id) { }"), url, "check")) {
            assertTrue(app.app() != null);
        }
        record Both(One<String> one, Many<String> many) { }
        var json = io.github.b077as.json.Json77.builder().build();
        assertEquals("{\"one\":\"a\",\"many\":[\"b\"]}", json.write(new Both(One.of("a"), Many.of(List.of("b")))));
        assertEquals("{\"one\":null,\"many\":null}", json.write(new Both(One.notLoaded("one"), Many.notLoaded("many"))));
    }

    @Test void mistakesFailTheBuild() throws Exception {
        Compile c = compile("@App @Use(Database.class) public class Main { }",
                "@Table(\"things\") public record Thing(@Id UUID id, Thread thread) { }",
                "@Table(\"other\") public record Other(@Id UUID id, String name) { }",
                """
                public interface Others extends Repo<Other, UUID> {
                    Optional<Other> findByName(String name);
                    @Query("select * from other where name = :nmae") List<Other> named(String name);
                    @Load("owner") @Query("select * from other") List<Other> withOwner();
                }
                """,
                "@Component public class Uses { public Uses(Others others) { } }",
                "@Component public final class Closed { @Tx public void run() { } }");
        assertFalse(c.ok);
        for (String part : List.of("a @Table cannot store thread", "findByName needs @Query", "the SQL has no :name", "Other has no relation owner",
                "cannot be final")) {
            assertTrue(c.errors().contains(part), part + " in " + c.errors());
        }
    }
}
