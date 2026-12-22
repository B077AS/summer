package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.security.Passwords;
import io.github.b077as.summer.security.SecurityGuard;
import io.github.b077as.summer.security.Sessions;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Logins, sessions, requests forged from other sites, guessing, and who a socket belongs to. */
class SessionsTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.http.*; import io.github.b077as.summer.stomp.*; import io.github.b077as.summer.starter.*; ";

    private static final String ACCOUNT = "public record Account(String id, String passwordHash) implements User { }";

    /** ann has an argon2id hash, bob a bcrypt one; both have the password "secret". It counts lookups by id. */
    private static final String STORE = "@Component public class Accounts implements UserStore, java.util.function.Supplier<String> {"
            + " private final Map<String, Account> all = new HashMap<>(); private int reads; private String moved = \"\";"
            + " public Accounts() { all.put(\"ann\", new Account(\"ann\", Passwords.hash(\"secret\")));"
            + "                    all.put(\"bob\", new Account(\"bob\", Passwords.bcrypt(\"secret\"))); }"
            + " public synchronized Optional<Account> byId(String id) { reads++; return Optional.ofNullable(all.get(id)); }"
            + " public Optional<Account> byLogin(String login) { return Optional.ofNullable(all.get(login)); }"
            + " public void rehashed(User user, String hash) { moved += user.id() + \":\" + hash.substring(0, 9) + \";\"; }"
            + " public String get() { return reads + \" \" + moved; } }";

    private static final String API = "@Controller public class Api {"
            + " @Get(\"/me\") String me() { return Auth.user(Account.class).id(); }"
            + " @Post(\"/change\") String change() { return \"changed\"; }"
            + " @Get(\"/open\") @Public String open() { return \"open\"; } }";

    private Compile compile(String use, String... sources) throws Exception {
        String[] all = new String[sources.length + 3];
        all[0] = IMPORTS + "@App @Use(" + use + ") public class Main { }";
        all[1] = IMPORTS + ACCOUNT;
        all[2] = IMPORTS + STORE;
        for (int i = 0; i < sources.length; i++) all[i + 3] = IMPORTS + sources[i];
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all).expectSuccess();
    }

    private static InProcess.Result login(Handler h, String user, String password, String... headers) {
        InProcess.Call call = InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded")
                .body("login=" + user + "&password=" + password);
        for (int i = 0; i < headers.length; i += 2) call.header(headers[i], headers[i + 1]);
        return call.send(h);
    }

    private static String cookie(InProcess.Result result) {
        assertEquals(204, result.status(), result.text());
        return result.header("Set-Cookie").split(";")[0];
    }

    private static InProcess.Result me(Handler h, String cookie) { return InProcess.get("/me").header("Cookie", cookie).send(h); }

    @Test void loggingInAndOut() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var wrong = login(h, "ann", "nope");
            var nobody = login(h, "eve", "secret");
            assertEquals(401, wrong.status());
            assertEquals(wrong.status(), nobody.status());
            assertEquals(wrong.text(), nobody.text());
            var in = login(h, "ann", "secret");
            String set = in.header("Set-Cookie");
            assertTrue(set.startsWith("__Host-session=") && set.contains("; Path=/") && set.contains("; Secure")
                    && set.contains("; HttpOnly") && set.contains("; SameSite=Lax") && !set.contains("Domain"), set);
            String cookie = cookie(in);
            assertEquals("ann", me(h, cookie).text());
            assertEquals("no-store", me(h, cookie).header("Cache-Control"));
            assertEquals(401, me(h, "__Host-session=made-up").status());
            // logging in again gives a new cookie and ends the one presented
            String second = cookie(login(h, "ann", "secret", "Cookie", cookie));
            assertNotEquals(cookie, second);
            assertEquals(401, me(h, cookie).status());
            var out = InProcess.post("/logout").header("Cookie", second).send(h);
            assertEquals(204, out.status());
            assertTrue(out.header("Set-Cookie").contains("Max-Age=0"));
            assertEquals(401, me(h, second).status());
            assertEquals(List.of("GET /open", "POST /login", "POST /logout"), app.get(SecurityGuard.class).publicRoutes());
        }
    }

    @Test void aBcryptAccountLogsInAndIsOfferedANewHash() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            cookie(login(h, "bob", "secret"));
            assertEquals("0 bob:$argon2id;", c.value(app, "t.Accounts"));
        }
    }

    @Test void anotherSiteCannotActForTheUser() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.trusted-origins", "https://friend.example").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            for (String[] headers : new String[][]{{"Sec-Fetch-Site", "cross-site"}, {"Sec-Fetch-Site", "same-site"},
                    {"Origin", "https://evil.example"}, {"Origin", "null"}}) {
                var call = InProcess.post("/change").header("Cookie", cookie).header("Host", "here.example").header(headers[0], headers[1]);
                assertEquals(403, call.send(h).status(), headers[1]);
                assertEquals(403, login(h, "ann", "secret", headers[0], headers[1], "Host", "here.example").status(), headers[1]);
            }
            for (String[] headers : new String[][]{{"Sec-Fetch-Site", "same-origin"}, {"Sec-Fetch-Site", "none"},
                    {"Origin", "https://here.example"}, {"Origin", "https://friend.example"}, {"X-None", "a client that is no browser"}}) {
                var call = InProcess.post("/change").header("Cookie", cookie).header("Host", "here.example").header(headers[0], headers[1]);
                assertEquals(200, call.send(h).status(), headers[1]);
            }
        }
    }

    @Test void theRedirectAfterLoginStaysHere() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.login.attempts", "100").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("/a/b?x=1", redirect(h, "%2Fa%2Fb%3Fx%3D1"));
            for (String next : List.of("https%3A%2F%2Fevil.example", "%2F%2Fevil.example", "%2F%5Cevil.example", "%2F%09%2Fevil.example",
                    "%2Fa%0D%0ASet-Cookie%3Ax", "evil", "javascript%3Aalert(1)")) {
                assertEquals("/", redirect(h, next), next);
            }
            assertEquals("/login?error", login(h, "ann", "no", "Accept", "text/html").header("Location"));
        }
    }

    private static String redirect(Handler h, String next) {
        var result = InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "text/html")
                .body("login=ann&password=secret&next=" + next).send(h);
        assertEquals(303, result.status(), next);
        return result.header("Location");
    }

    @Test void guessingStopsAfterAFewTries() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.login.attempts", "3").start()) {
            Handler h = app.get(Handler.class);
            var here = new InetSocketAddress("192.0.2.1", 5000);
            var elsewhere = new InetSocketAddress("192.0.2.2", 5000);
            for (int i = 0; i < 3; i++) assertEquals(401, attempt(h, here, "ann", "no").status());
            var blocked = attempt(h, here, "ann", "secret");
            assertEquals(429, blocked.status());
            assertTrue(Long.parseLong(blocked.header("Retry-After")) > 0);
            assertEquals(429, attempt(h, here, "ANN", "secret").status());
            assertEquals(204, attempt(h, elsewhere, "ann", "secret").status(), "the owner is not locked out from elsewhere");
        }
    }

    private static InProcess.Result attempt(Handler h, InetSocketAddress from, String user, String password) {
        return InProcess.post("/login").from(from).header("Content-Type", "application/x-www-form-urlencoded")
                .body("login=" + user + "&password=" + password).send(h);
    }

    @Test void sessionsEnd() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.session.idle", "300ms").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            assertEquals(200, me(h, cookie).status());
            Thread.sleep(600);
            assertEquals(401, me(h, cookie).status());
        }
        try (Container app = c.app("t.MainWiring").property("security.session.lifetime", "300ms").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            Thread.sleep(600);
            assertEquals(401, me(h, cookie).status());
        }
    }

    @Test void theUserIsReadFreshUnlessACacheIsAskedFor() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            for (int i = 0; i < 3; i++) me(h, cookie);
            InProcess.get("/open").header("Cookie", cookie).send(h);
            assertEquals("3 ", c.value(app, "t.Accounts"), "one read for each request that asks, none for the public one");
        }
        try (Container app = c.app("t.MainWiring").property("security.users.cache", "1h").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            for (int i = 0; i < 3; i++) me(h, cookie);
            assertEquals("1 ", c.value(app, "t.Accounts"));
            app.get(Sessions.class).forget("ann");
            me(h, cookie);
            assertEquals("2 ", c.value(app, "t.Accounts"));
            app.get(Sessions.class).logoutAll("ann");
            assertEquals(401, me(h, cookie).status());
        }
    }

    @Test void headersAreSetAndARouteCanReplaceThem() throws Exception {
        Compile c = compile("FormLogin.class", API, "@Controller public class Framed {"
                + " @Get(\"/framed\") @Public void framed(Response r) { r.setHeader(\"X-Frame-Options\", \"SAMEORIGIN\"); r.body(\"\"); } }");
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var open = InProcess.get("/open").send(h);
            assertEquals("nosniff", open.header("X-Content-Type-Options"));
            assertEquals("DENY", open.header("X-Frame-Options"));
            assertEquals("DENY", InProcess.get("/me").send(h).header("X-Frame-Options"), "on refusals too");
            assertEquals("SAMEORIGIN", InProcess.get("/framed").send(h).header("X-Frame-Options"));
        }
    }

    /** Collects what a socket receives; a close arrives as {@code closed <code>}. */
    private static final class Listener implements WebSocket.Listener {
        final LinkedBlockingQueue<String> received = new LinkedBlockingQueue<>();
        private final StringBuilder part = new StringBuilder();

        @Override public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                received.add(part.toString());
                part.setLength(0);
            }
            socket.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
            received.add("closed " + code);
            return null;
        }

        String next() throws InterruptedException { return String.valueOf(received.poll(5, TimeUnit.SECONDS)); }
    }

    private static WebSocket connect(int port, String path, String cookie, Listener listener) {
        return HttpClient.newHttpClient().newWebSocketBuilder().header("Cookie", cookie)
                .buildAsync(URI.create("ws://127.0.0.1:" + port + path), listener).join();
    }

    private static String cookieOverTheWire(int port) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("login=ann&password=secret")).build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding());
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
    }

    @Test void aSocketKnowsItsUserAndClosesWhenTheyLeave() throws Exception {
        Compile c = compile("{FormLogin.class, ServerModule.class}", API,
                "@Socket(\"/who\") public class Who implements SocketHandler {"
                        + " public void message(io.github.b077as.summer.http.WebSocket s, String text) throws Exception { s.send(Auth.id()); } }");
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            String cookie = cookieOverTheWire(port);
            var first = new Listener();
            var second = new Listener();
            WebSocket one = connect(port, "/who", cookie, first);
            WebSocket other = connect(port, "/who", cookieOverTheWire(port), second);
            one.sendText("?", true).join();
            assertEquals("ann", first.next());
            // logging out one session closes its socket and leaves the other
            var out = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/logout")).header("Cookie", cookie)
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            HttpClient.newHttpClient().send(out, HttpResponse.BodyHandlers.discarding());
            assertEquals("closed 1008", first.next());
            other.sendText("?", true).join();
            assertEquals("ann", second.next());
            app.get(Sessions.class).logoutAll("ann");
            assertEquals("closed 1008", second.next());
        }
    }

    @Test void stompDestinationsFollowTheSameRules() throws Exception {
        Compile c = compile("{FormLogin.class, ServerModule.class, Stomp.class}", API,
                "@Component public class Paths implements SecurityRules { public void rules(Rules r) {"
                        + " r.group(\"/topic/admin/**\").role(\"admin\"); } }",
                "@Component public class Chat { private final Stomp stomp; public Chat(Stomp stomp) { this.stomp = stomp; }"
                        + " @Topic(\"/say\") void say(String text) { stomp.send(\"/topic/room\", Auth.id() + \": \" + text); }"
                        + " @Topic(\"/wipe\") @Allow(\"admin\") void wipe(String text) { stomp.send(\"/topic/room\", \"wiped\"); } }");
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            String cookie = cookieOverTheWire(port);
            var room = new Listener();
            WebSocket socket = stomp(port, cookie, room);
            frame(socket, "SUBSCRIBE\nid:1\ndestination:/topic/room\n\n");
            frame(socket, "SEND\ndestination:/say\n\nhi");
            String message = room.next();
            assertTrue(message.startsWith("MESSAGE") && message.contains("ann: hi"), message);
            frame(socket, "SEND\ndestination:/wipe\n\nx");
            assertTrue(room.next().startsWith("ERROR"), "ann is no admin");

            var spy = new Listener();
            frame(stomp(port, cookie, spy), "SUBSCRIBE\nid:1\ndestination:/topic/admin/audit\n\n");
            assertTrue(spy.next().startsWith("ERROR"), "nor may ann listen in");
        }
    }

    private static WebSocket stomp(int port, String cookie, Listener listener) throws Exception {
        WebSocket socket = connect(port, "/stomp", cookie, listener);
        frame(socket, "CONNECT\naccept-version:1.2\nhost:x\n\n");
        assertTrue(listener.next().startsWith("CONNECTED"));
        return socket;
    }

    private static void frame(WebSocket socket, String text) { socket.sendText(text + "\0", true).join(); }
}
