package check;

import io.github.b077as.summer.core.App;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.data.Database;
import io.github.b077as.summer.data.Db;
import io.github.b077as.summer.mail.Mail;
import io.github.b077as.summer.mail.Mailer;
import io.github.b077as.summer.monitor.Monitor;
import io.github.b077as.summer.redis.Redis;
import io.github.b077as.summer.scheduler.Scheduler;
import io.github.b077as.summer.security.FormLogin;
import io.github.b077as.summer.security.Passwords;
import io.github.b077as.summer.security.TokenLogin;
import io.github.b077as.summer.starter.ServerModule;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.sql.DataSource;

/**
 * What the sample does not use, in one application that calls itself and says what failed: security, TLS, HTTP/2, the
 * scheduler, the HTTP client, mail and file logging. {@code .github/native/check.sh} builds it natively, where a missing
 * reflection or resource hint shows up only when it is used. Arguments: a PKCS12 keystore for localhost, its password, the address of
 * a Redis.
 */
@App
@Use({ServerModule.class, Database.class, FormLogin.class, TokenLogin.class, Scheduler.class, Mailer.class, Monitor.class, Redis.class})
public class Main {
    static final String PASSWORD = "correct horse battery";
    private static int failures;

    public static void main(String[] args) throws Exception {
        var mail = Path.of("mail");
        Files.createDirectories(mail);
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.writeString(Path.of("dkim.pem"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(keys.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        var trusted = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(Path.of(args[0]))) {
            trusted.load(in, args[1].toCharArray());
        }

        try (Container app = Summer.builder(Main.class)
                .property("server.host", "127.0.0.1").property("server.port", "8443")
                .property("server.tls.keystore", args[0]).property("server.tls.keystore-password", args[1])
                .property("db.url", "jdbc:h2:mem:check;DB_CLOSE_DELAY=-1").property("db.schema", "apply")
                .property("security.store", "database").property("scheduler.store", "database")
                .property("events.store", "database").property("cache.store", "redis").property("redis.url", args[2])
                .property("security.jwt.secret", Base64.getEncoder().encodeToString(new byte[48]))
                .property("mail.folder", mail.toString()).property("mail.from", "Check <check@example.com>")
                .property("mail.dkim.domain", "example.com").property("mail.dkim.selector", "s1").property("mail.dkim.key", "dkim.pem")
                .property("metrics.token", "a-token-for-this-check")
                .start()) {
            run(app, trusted, mail);
        }
        System.out.println(failures == 0 ? "all checks passed" : failures + " checks FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void run(Container app, KeyStore trusted, Path mail) throws Exception {
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        var tls = SSLContext.getInstance("TLS");
        tls.init(null, trust.getTrustManagers(), null);
        var http = HttpClient.newBuilder().sslContext(tls).version(HttpClient.Version.HTTP_2).build();

        check("TLS and HTTP/2", () -> {
            var r = get(http, "/open");
            expect(r.statusCode() == 200 && r.version() == HttpClient.Version.HTTP_2, r.version() + " " + r.statusCode() + " " + r.body());
        });
        check("a stranger is refused", () -> expect(get(http, "/me").statusCode() == 401, get(http, "/me")));
        check("a large upload, kept on disk", () -> {
            String start = "--XX\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.bin\"\r\n\r\n";
            byte[] body = (start + "x".repeat(5_000_000) + "\r\n--XX--\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            var r = send(http, request("/files").header("Content-Type", "multipart/form-data; boundary=XX")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)));
            expect(r.statusCode() == 200 && r.body().equals("5000000"), r.statusCode() + " " + r.body());
        });
        check("change files in the image", () -> {
            long ran = app.get(Db.class).sql("select count(*) from check_ran").one(Long.class);
            expect(ran == 1, ran + " rows");
        });
        check("health and metrics", () -> {
            var health = get(http, "/health");
            expect(health.statusCode() == 200, health.statusCode() + " " + health.body());
            var r = send(http, request("/metrics").header("Authorization", "Bearer a-token-for-this-check").GET());
            for (String metric : new String[] {"health_check_up{check=\"database\"} 1", "jvm_memory_used_bytes{area=\"heap\"}", "jvm_gc_collections_total{",
                    "jvm_threads ", "process_cpu_seconds_total ", "http_route=\"/open\"", "db_pool_size{"}) {
                expect(r.body().contains(metric), metric + " is not in " + r.statusCode() + " " + r.body());
            }
        });
        check("a page of records as JSON", () -> {
            var r = get(http, "/things");
            expect(r.statusCode() == 200 && r.body().equals("{\"items\":[{\"name\":\"one\"}],\"number\":1,\"size\":10,\"total\":1}"), r.body());
        });
        check("a validation error as JSON", () -> {
            var r = send(http, request("/things").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"\"}")));
            expect(r.statusCode() == 400 && r.body().contains("\"field\":\"name\""), r.statusCode() + " " + r.body());
        });
        check("form login and its session", () -> {
            var wrong = form(http, "/login", "login=ann&password=wrong");
            var right = form(http, "/login", "login=ann&password=" + PASSWORD.replace(' ', '+'));
            String cookie = right.headers().firstValue("set-cookie").orElse("").split(";")[0];
            var me = send(http, request("/me").header("Cookie", cookie));
            expect(wrong.statusCode() == 401 && me.statusCode() == 200 && me.body().equals("ann"),
                    wrong.statusCode() + " " + right.statusCode() + " " + me.statusCode() + " " + me.body());
        });
        check("static files in the image", () -> {
            var right = form(http, "/login", "login=ann&password=" + PASSWORD.replace(' ', '+'));
            String cookie = right.headers().firstValue("set-cookie").orElse("").split(";")[0];
            var css = send(http, request("/css/check.css").header("Cookie", cookie));
            var part = send(http, request("/css/check.css").header("Cookie", cookie).header("Range", "bytes=0-3"));
            expect(css.statusCode() == 200 && css.body().startsWith("body {") && part.statusCode() == 206 && part.body().equals("body"),
                    css.statusCode() + " " + css.body() + " " + part.statusCode() + " " + part.body());
            for (String path : new String[] {"/css", "/css/", "/css/check.css/", "/css/none.css", "/logback.xml"}) {
                var none = send(http, request(path).header("Cookie", cookie));
                expect(none.statusCode() == 404, path + " " + none.statusCode() + " " + none.body());
            }
        });
        check("token login and a bearer call", () -> {
            var issued = form(http, "/token", "login=ann&password=" + PASSWORD.replace(' ', '+'));
            expect(issued.statusCode() == 200, issued.statusCode() + " " + issued.body());
            String token = issued.body().replaceAll(".*\"access_token\":\"([^\"]+)\".*", "$1");
            var me = send(http, request("/me").header("Authorization", "Bearer " + token));
            expect(me.statusCode() == 200 && me.body().equals("ann"), me.statusCode() + " " + me.body());
        });
        check("common passwords are known", () -> expect(Passwords.weakness("password1234").isPresent(), "not found weak"));
        check("argon2id and bcrypt", () -> expect(Passwords.verify(PASSWORD, Passwords.hash(PASSWORD))
                && Passwords.verify(PASSWORD, Passwords.bcrypt(PASSWORD)), "a hash did not verify"));
        check("scheduled and one-off jobs", () -> {
            app.get(Once.class).now("k", new Once.Order("first"));
            var work = app.get(Work.class);
            for (int i = 0; i < 100 && (work.repeated.get() < 2 || !work.once.contains("first")); i++) Thread.sleep(100);
            expect(work.repeated.get() >= 2 && work.once.contains("first"), work.repeated.get() + " " + work.once);
        });
        check("a shared event, written by another server", () -> {
            app.events().publish(new Moved("here", List.of(new Moved.Step(1, 2))));
            var work = app.get(Work.class);
            try (var connection = app.get(DataSource.class).getConnection(); var statement = connection.createStatement()) {
                String own = "";
                for (int i = 0; i < 100 && own.isEmpty(); i++) {
                    Thread.sleep(50);
                    try (var rows = statement.executeQuery("select data from summer_events where name = 'check.Moved'")) {
                        if (rows.next()) own = rows.getString(1);
                    }
                }
                expect(own.equals("{\"to\":\"here\",\"steps\":[{\"x\":1,\"y\":2}]}"), "written as " + own);
                statement.execute("insert into summer_events (sender, number, name, data) values ('other', 1, 'check.Moved', '" + own.replace("here", "there") + "')");
            }
            for (int i = 0; i < 100 && !work.moves.contains("there 2"); i++) Thread.sleep(50);
            expect(work.moves.equals(Set.of("here 2", "there 2")), work.moves);
        });
        check("values in Redis", () -> {
            var baskets = app.get(Baskets.class);
            baskets.add("ann", "tea");
            var basket = baskets.add("ann", "milk");
            expect(basket.items().toString().equals("[Line[name=tea, count=1], Line[name=milk, count=1]]"), basket);
        });
        check("what a method returned, shared through Redis", () -> {
            var baskets = app.get(Baskets.class);
            var first = baskets.offer(1);
            // a server whose connection ended drops its own copies and reads those of Redis
            try (var other = Redis.at(app.settings().get("redis.url", ""))) {
                other.run("CLIENT", "KILL", "TYPE", "normal", "SKIPME", "yes");
            }
            for (int i = 0; i < 100 && baskets.offer(1) == first; i++) Thread.sleep(20);
            expect(baskets.offer(1) != first && baskets.offer(1).equals(first) && baskets.loaded.get() == 1, baskets.offer(1) + " " + baskets.loaded.get());
        });
        check("the HTTP client", () -> {
            try (var client = io.github.b077as.summer.client.Http.to("https://localhost:8443").trust(trusted)
                    .timeout(Duration.ofSeconds(10)).build()) {
                var reply = client.post("/echo").json(new NewThing("sent")).send();
                expect(reply.status() == 200 && reply.json(NewThing.class).name().equals("sent"), reply.status());
            }
        });
        check("mail, signed", () -> {
            app.get(Mailer.class).send(Mail.to("Zoë <zoe@example.com>").subject("Héllo").text("body"));
            try (Stream<Path> files = Files.list(mail)) {
                String message = Files.readString(files.findFirst().orElseThrow());
                expect(message.contains("DKIM-Signature:") && message.contains("Subject:"), message);
            }
        });
        check("the log file", () -> {
            String log = Files.readString(Path.of("check.log"));
            expect(log.contains("listening"), log);
        });
    }

    private static HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("https://localhost:8443" + path)).timeout(Duration.ofSeconds(10));
    }

    private static HttpResponse<String> send(HttpClient http, HttpRequest.Builder request) throws IOException, InterruptedException {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> get(HttpClient http, String path) throws IOException, InterruptedException {
        return send(http, request(path));
    }

    private static HttpResponse<String> form(HttpClient http, String path, String body) throws IOException, InterruptedException {
        return send(http, request(path).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
    }

    private interface Check { void run() throws Exception; }

    private static void check(String name, Check check) {
        try {
            check.run();
            System.out.println("ok    " + name);
        } catch (Throwable failed) {
            failures++;
            System.out.println("FAIL  " + name + ": " + failed);
        }
    }

    private static void expect(boolean condition, Object otherwise) {
        if (!condition) throw new AssertionError(String.valueOf(otherwise));
    }
}
