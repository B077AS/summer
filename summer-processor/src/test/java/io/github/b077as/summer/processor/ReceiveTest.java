package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @Receive}: which method gets a message, who may send it, and what fails the build. */
class ReceiveTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.stomp.*; "
            + "import io.github.b077as.summer.starter.ServerModule; import io.github.b077as.summer.http.WebSocket; "
            + "import io.github.b077as.summer.http.Request; ";
    private static final String SECURED = "import io.github.b077as.summer.security.*; ";

    private static final String MEMBER = "public record Member(String name) { }";
    private static final String SAY = "public record Say(@Length(min = 1, max = 5) String text, @Nullable String note) { }";
    private static final String NULLABLE = "@java.lang.annotation.Target({java.lang.annotation.ElementType.TYPE_USE})"
            + " public @interface Nullable { }";
    private static final String MEMBERS = "@Socket(\"/ws\") public class Members extends JsonSocket<Member> {"
            + " protected Member connected(WebSocket s) { return new Member(s.request().headers().first(\"X-User\")); } }";

    private Compile compile(boolean secured, String... sources) throws Exception {
        List<String> all = new ArrayList<>();
        for (String s : sources) all.add(IMPORTS + (secured ? SECURED : "") + s);
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all.toArray(String[]::new));
    }

    /** Collects what a socket receives; a close arrives as {@code closed <code>}. */
    private static final class Client implements WebSocket.Listener {
        private final LinkedBlockingQueue<String> received = new LinkedBlockingQueue<>();
        private WebSocket socket;

        Client(int port, String path, String user) {
            var builder = HttpClient.newHttpClient().newWebSocketBuilder();
            if (user != null) builder.header("X-User", user);
            socket = builder.buildAsync(URI.create("ws://127.0.0.1:" + port + path), this).join();
        }

        @Override public CompletionStage<?> onText(WebSocket from, CharSequence data, boolean last) {
            received.add(data.toString());
            from.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket from, int code, String reason) {
            received.add("closed " + code);
            return null;
        }

        String next() throws InterruptedException { return String.valueOf(received.poll(5, TimeUnit.SECONDS)); }

        String ask(String type, String payload) throws InterruptedException {
            socket.sendText("{\"type\":\"" + type + "\",\"payload\":" + payload + "}", true).join();
            return next();
        }
    }

    private static int port(Container app) { return app.get(WebServer.class).port().orElseThrow(); }

    @Test void methodsAnywhereReceiveInTheOrderTheyLike() throws Exception {
        Compile c = compile(false, "@App @Use(ServerModule.class) public class Main { }", MEMBER, SAY, NULLABLE,
                "@Socket(\"/ws\") public class Members extends JsonSocket<Member> {"
                        + " protected Member connected(WebSocket s) { return new Member(s.request().headers().first(\"X-User\")); }"
                        + " protected void disconnected(Member who) { send(m -> true, \"LEFT\", who); }"
                        + " @Receive(\"WHO\") void who(WebSocket s, Member from) { send(s, \"YOU\", from); } }",
                // it needs the socket, and the socket's registrations need it: no cycle
                "@Component public class Talk { private final Members members; Talk(Members members) { this.members = members; }"
                        + " @Receive(\"SAY\") void say(Member from, Say say) { members.send(m -> true, \"SAID\", from.name() + \": \" + say.text()); }"
                        + " @Receive(\"COUNT\") void count() { members.send(m -> true, \"COUNT\", members.connections().size()); }"
                        + " @Receive(\"ECHO\") void echo(String text, WebSocket s) { members.send(s, \"ECHO\", text); } }",
                "@Component @When(property = \"off\") public class Off { @Receive(\"OFF\") void off() { } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            var ann = new Client(port(app), "/ws", "ann");
            assertEquals("{\"type\":\"YOU\",\"payload\":{\"name\":\"ann\"}}", ann.ask("WHO", "null"));
            var bob = new Client(port(app), "/ws", "bob");
            assertEquals("{\"type\":\"YOU\",\"payload\":{\"name\":\"bob\"}}", bob.ask("WHO", "null"));
            assertEquals("{\"type\":\"SAID\",\"payload\":\"ann: hi\"}", ann.ask("SAY", "{\"text\":\"hi\"}"));
            assertEquals("{\"type\":\"SAID\",\"payload\":\"ann: hi\"}", bob.next());
            assertEquals("{\"type\":\"ECHO\",\"payload\":\"x\"}", ann.ask("ECHO", "\"x\""));
            assertEquals("{\"type\":\"COUNT\",\"payload\":2}", ann.ask("COUNT", "null"));
            assertEquals("{\"type\":\"COUNT\",\"payload\":2}", bob.next());
            assertEquals("{\"type\":\"ERROR\",\"payload\":{\"of\":\"SAY\",\"status\":400,\"detail\":\"validation failed\","
                    + "\"errors\":[{\"field\":\"text\",\"message\":\"at most 5 characters\"}]}}", ann.ask("SAY", "{\"text\":\"too long\"}"));
            assertTrue(ann.ask("SAY", "{}").contains("\"message\":\"required\""));
            assertTrue(ann.ask("OFF", "null").contains("\"status\":404"), "a component that is off receives nothing");
            bob.socket.sendClose(1000, "").join();
            assertEquals("{\"type\":\"LEFT\",\"payload\":{\"name\":\"bob\"}}", ann.next());
        }
    }

    private static final String LOGIN = "@Component public class Header implements Authenticator {"
            + " public Optional<User> authenticate(Request r) { String who = r.headers().first(\"X-User\");"
            + "   return who == null ? Optional.empty() : Optional.of(User.of(who, who.equals(\"root\") ? \"admin\" : \"user\")); } }";
    private static final String EVENTS = "@Component public class Heard implements java.util.function.Supplier<List<String>> {"
            + " private final List<String> all = Collections.synchronizedList(new ArrayList<>());"
            + " @On void on(SecurityEvent.Denied e) { all.add(e.toString()); } public List<String> get() { return all; } }";

    @Test void aMessageFollowsTheRulesOfARoute() throws Exception {
        Compile c = compile(true, "@App @Use({ServerModule.class, Security.class, Stomp.class}) public class Main { }", LOGIN, EVENTS, MEMBER, SAY, NULLABLE,
                MEMBERS, "@Component public class Talk { private final Members members; Talk(Members members) { this.members = members; }"
                        + " @Receive(\"ID\") void id(WebSocket s) { members.send(s, \"ID\", Auth.id()); }"
                        + " @Receive(\"WIPE\") @Allow(\"admin\") void wipe(Say say, WebSocket s) { members.send(s, \"WIPED\", null); }"
                        + " @Receive(\"OWN\") void own() { Auth.require(\"admin\"); }"
                        + " @Receive(\"TICK\") @Limit(value = 2, per = \"1h\") void tick(WebSocket s) { members.send(s, \"TOCK\", null); }"
                        + " @Topic(\"/say\") void say(Say say) { } @Topic(\"/wipe\") @Allow(\"admin\") void wiped(Say say) { } }",
                "@Component @Allow(\"admin\") public class Admin { private final Members members; Admin(Members members) { this.members = members; }"
                        + " @Receive(\"BAN\") void ban(WebSocket s) { members.send(s, \"BANNED\", null); }"
                        + " @Receive(\"LOOK\") @Allow void look(WebSocket s) { members.send(s, \"SEEN\", null); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            var ann = new Client(port(app), "/ws", "ann");
            var root = new Client(port(app), "/ws", "root");
            assertEquals("{\"type\":\"ID\",\"payload\":\"ann\"}", ann.ask("ID", "null"));
            // refused before the payload is looked at
            assertEquals("{\"type\":\"ERROR\",\"payload\":{\"of\":\"WIPE\",\"status\":403,\"detail\":\"not allowed\"}}", ann.ask("WIPE", "[1]"));
            assertTrue(ann.ask("BAN", "null").contains("\"status\":403"), "the class's annotation counts");
            assertEquals("{\"type\":\"SEEN\"}", ann.ask("LOOK", "null"));
            assertTrue(ann.ask("OWN", "null").contains("\"status\":403"));
            assertEquals("{\"type\":\"WIPED\"}", root.ask("WIPE", "{\"text\":\"x\"}"));
            assertEquals("{\"type\":\"BANNED\"}", root.ask("BAN", "null"));
            for (int i = 0; i < 2; i++) assertEquals("{\"type\":\"TOCK\"}", ann.ask("TICK", "null"));
            String slow = ann.ask("TICK", "null");
            assertTrue(slow.contains("\"status\":429") && slow.contains("\"retryAfter\":"), slow);
            assertEquals("{\"type\":\"TOCK\"}", root.ask("TICK", "null"), "per user");

            // a @Topic checks constraints too, and its refusals are reported
            for (var each : java.util.Map.of("/say\n\n{\"text\":\"too long\"}", "is not what this destination takes",
                    "/wipe\n\n{\"text\":\"x\"}", "not allowed").entrySet()) {
                var stomp = new Client(port(app), "/stomp", "ann");
                stomp.socket.sendText("CONNECT\naccept-version:1.2\n\n\0", true).join();
                stomp.next();
                stomp.socket.sendText("SEND\ndestination:" + each.getKey() + "\0", true).join();
                String answer = stomp.next();
                assertTrue(answer.startsWith("ERROR") && answer.contains(each.getValue()), answer);
            }
            var spy = new Client(port(app), "/stomp", "ann");
            spy.socket.sendText("CONNECT\naccept-version:1.2\n\n\0", true).join();
            spy.next();
            assertEquals(List.of("/ws WIPE", "/ws BAN", "/ws OWN", "/wipe").stream()
                    .map(what -> "Denied[userId=ann, method=message, path=" + what + "]").toList(), c.value(app, "t.Heard"));
        }
    }

    @Test void aStrangerMayDoWhatThePublicSocketAllows() throws Exception {
        Compile c = compile(true, "@App @Use({ServerModule.class, Security.class}) public class Main { }", LOGIN, MEMBER,
                MEMBERS.replace("@Socket", "@Public @Socket").replace("} }", "}"
                        + " @Override public int maxMessageBytes() { return 200; }"
                        + " @Receive(\"HI\") void hi(WebSocket s) { send(s, \"HI\", null); }"
                        + " @Receive(\"IN\") @Allow void in(WebSocket s) { send(s, \"IN\", null); } }"),
                "@Component @Allow public class Staff { private final Members members; Staff(Members members) { this.members = members; }"
                        + " @Receive(\"OPEN\") @Public void open(WebSocket s) { members.send(s, \"OPEN\", null); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            var stranger = new Client(port(app), "/ws", null);
            assertEquals("{\"type\":\"HI\"}", stranger.ask("HI", "null"));
            assertEquals("{\"type\":\"OPEN\"}", stranger.ask("OPEN", "null"));
            assertTrue(stranger.ask("IN", "null").contains("\"status\":401"));
            assertEquals("{\"type\":\"IN\"}", new Client(port(app), "/ws", "ann").ask("IN", "null"));
            assertEquals("closed 1009", stranger.ask("HI", "\"" + "x".repeat(200) + "\""), "the guard keeps the socket's own limit");
        }
    }

    @Test void severalSocketsAreTold() throws Exception {
        String other = "@Socket(\"/other\") public class Other extends JsonSocket<WebSocket> {"
                + " protected WebSocket connected(WebSocket s) { return s; } @Receive(\"A\") void a(WebSocket s) { send(s, \"OTHER\", null); }"
                + " @Override public int maxMessageBytes() { return 200; } }";
        Compile c = compile(false, "@App @Use(ServerModule.class) public class Main { }", MEMBER, MEMBERS, other,
                "@Component public class Talk { private final Members members; Talk(Members members) { this.members = members; }"
                        + " @Receive(value = \"A\", on = Members.class) void a(WebSocket s) { members.send(s, \"MEMBERS\", null); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            assertEquals("{\"type\":\"MEMBERS\"}", new Client(port(app), "/ws", "ann").ask("A", "null"));
            var small = new Client(port(app), "/other", null);
            assertEquals("{\"type\":\"OTHER\"}", small.ask("A", "null"));
            assertEquals("closed 1009", small.ask("A", "\"" + "x".repeat(200) + "\""));
        }
        fails("say which one", MEMBER, MEMBERS, other, talk("@Receive(\"B\") void b() { }"));
        fails("that is not a @Socket", MEMBER, MEMBERS, other, talk("@Receive(value = \"B\", on = Member.class) void b() { }"));
    }

    @Test void aSocketOfAnotherSite() throws Exception {
        Compile c = compile(true, "@App @Use({ServerModule.class, Security.class}) @Site(\"admin\") public class Main { }", LOGIN, MEMBER,
                "@Controller public class Home { @Get @Public String home() { return \"\"; } }",
                MEMBERS.replace("(\"/ws\")", "(value = \"/ws\", site = \"admin\")"),
                "@Component public class Rule implements SecurityRules { public void rules(Rules r) {"
                        + " r.site(\"admin\").group(\"/**\").role(\"admin\"); } }",
                "@Component public class Talk { private final Members members; Talk(Members members) { this.members = members; }"
                        + " @Receive(\"SITE\") @Allow void site(WebSocket s) { members.send(s, \"SITE\", CurrentSite.current()); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("server.port", "0").property("server.host", "127.0.0.1")
                .property("server.sites.admin.port", "8082").start()) {
            int admin = app.get(WebServer.class).port("admin").orElseThrow();
            assertEquals("{\"type\":\"SITE\",\"payload\":\"admin\"}", new Client(admin, "/ws", "root").ask("SITE", "null"));
            assertThrows(CompletionException.class, () -> new Client(admin, "/ws", "ann"), "the site's own rule");
            assertThrows(CompletionException.class, () -> new Client(port(app), "/ws", "root"), "the main site has no such socket");
        }
    }

    private static String talk(String method) { return "@Component public class Talk { " + method + " }"; }

    private void fails(String expected, String... sources) throws Exception {
        boolean secured = String.join("", sources).contains("security");
        List<String> all = new ArrayList<>(List.of("@App public class Main { }"));
        all.addAll(List.of(sources));
        Compile c = compile(secured, all.toArray(String[]::new));
        assertTrue(!c.ok && c.errors().contains(expected), "expected \"" + expected + "\" in:\n" + c.errors());
    }

    private void failsSecured(String expected, String... sources) throws Exception {
        List<String> all = new ArrayList<>(List.of("@App @Use(Security.class) public class Main { }", LOGIN, MEMBER));
        all.addAll(List.of(sources));
        Compile c = compile(true, all.toArray(String[]::new));
        assertTrue(!c.ok && c.errors().contains(expected), "expected \"" + expected + "\" in:\n" + c.errors());
    }

    @Test void whatCannotWorkDoesNotCompile() throws Exception {
        fails("@Receive needs a socket", talk("@Receive(\"A\") void a() { }"));
        fails("@Receive needs a socket", talk("@Receive(\"A\") void a() { }"), "@Controller public class C { @Get void c() { } }");
        fails("names the type", MEMBER, MEMBERS, talk("@Receive(\" \") void a() { }"));
        fails("is what refusals are sent as", MEMBER, MEMBERS, talk("@Receive(\"ERROR\") void a() { }"));
        fails("two @Receive methods for A on Members", MEMBER, MEMBERS, talk("@Receive(\"A\") void a() { } @Receive(\"A\") void b() { }"));
        fails("returns void", MEMBER, MEMBERS, talk("@Receive(\"A\") String a() { return \"\"; }"));
        fails("visible instance method", MEMBER, MEMBERS, talk("@Receive(\"A\") private void a() { }"));
        fails("visible instance method", MEMBER, MEMBERS, talk("@Receive(\"A\") static void a() { }"));
        for (String wrong : List.of("String a, String b", "List<String> a", "int a", "Request a", "byte[] a", "Member m, Optional<String> b")) {
            fails("takes the payload (one class or record that is not generic), Member for the sender", MEMBER, MEMBERS,
                    talk("@Receive(\"A\") void a(" + wrong + ") { }"));
        }
        fails("nothing would receive this", MEMBER, MEMBERS, "public class Talk { @Receive(\"A\") void a() { } }");
        fails("nothing would receive this", MEMBER, MEMBERS, "public abstract class Talk { @Receive(\"A\") void a() { } }");
        fails("is a singleton", MEMBER, MEMBERS, "@Component @PerRequest public class Talk { @Receive(\"A\") void a() { } }");
        fails("@Receive needs a socket", "@Socket(\"/a\") public class A implements io.github.b077as.summer.http.SocketHandler { @Receive(\"A\") void a() { } }");

        failsSecured("@Public opens nothing here", MEMBERS, talk("@Receive(\"A\") @Public void a() { }"));
        failsSecured("@Public opens nothing here", MEMBERS, "@Component @Public public class Talk { @Receive(\"A\") void a() { } }");
        failsSecured("@Limit is at least 1 call", MEMBERS, talk("@Receive(\"A\") @Limit(value = 0, per = \"1s\") void a() { }"));
        failsSecured("would protect nothing", MEMBERS, talk("@Receive(\"A\") void a() { } @Allow void b() { }"));
        Compile unguarded = compile(true, "@App public class Main { }", MEMBER, MEMBERS, talk("@Receive(\"A\") @Allow void a() { }"));
        assertTrue(unguarded.errors().contains("add @Use(Security.class)"), unguarded.errors());
    }
}
