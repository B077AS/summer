import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Calls every route of a running {@code summer-sample} on port 8080: {@code java SampleCheck.java}. */
public class SampleCheck {
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static int failures;

    public static void main(String[] args) throws Exception {
        for (int i = 0; ; i++) {
            try (var probe = new Socket("127.0.0.1", 8080)) {
                break;
            } catch (IOException notYet) {
                if (i == 100) throw notYet;
                Thread.sleep(100);
            }
        }
        try (var feed = new Socket("127.0.0.1", 8080)) {
            feed.setSoTimeout(5_000);
            feed.getOutputStream().write("GET /feed HTTP/1.1\r\nHost: t\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            var events = feed.getInputStream();
            await(events, "following");
            expect("POST", "/notes", "{\"text\":\"buy milk\"}", 200, "\"text\":\"buy milk\"");
            await(events, "data: buy milk");
            System.out.println("ok    server-sent events");
        }
        expect("GET", "/notes?search=milk", null, 200, "buy milk");
        expect("GET", "/notes/999", null, 404, "no note 999");
        expect("POST", "/notes", "{\"text\":\"  \"}", 400, "\"field\":\"text\"");
        expect("GET", "/board", null, 200, "<h1>Notes</h1>");
        expect("GET", "/board", null, 200, "lang=\"it\"", "Accept-Language", "it");
        expect("GET", "/board/1", null, 200, "buy milk");
        expect("POST", "/board", "text=from+a+form", 200, "from a form", "Content-Type", "application/x-www-form-urlencoded",
                "Sec-Fetch-Site", "same-origin");
        expect("GET", "/site.css", null, 200, "max-width");
        expect("GET", "/nothing.css", null, 404, "");
        expect("GET", "/summer/htmx.js", null, 200, "htmx");
        expect("GET", "/summer/pages.js", null, 200, "sm-modal");
        expect("GET", "/openapi.json", null, 200, "\"/notes/{id}\"");
        String docs = expect("GET", "/docs", null, 200, "swagger-ui-bundle.js");
        var refs = Pattern.compile("(?:src|href)=\"([^\"]+)\"").matcher(docs);
        while (refs.find()) {
            String ref = refs.group(1);
            expect("GET", URI.create("/docs").resolve(ref).getPath(), null, 200, "");
        }

        var echoed = new CompletableFuture<String>();
        var chat = HTTP.newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:8080/chat"), new WebSocket.Listener() {
            @Override public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                echoed.complete(data.toString());
                return null;
            }
        }).get(5, TimeUnit.SECONDS);
        chat.sendText("{\"type\":\"SAY\",\"payload\":{\"text\":\"hi\"}}", true);
        String said = echoed.get(5, TimeUnit.SECONDS);
        if (!said.equals("{\"type\":\"SAID\",\"payload\":{\"text\":\"hi\"}}")) throw new AssertionError("the chat did not repeat: " + said);
        System.out.println("ok    websocket");
        System.out.println(failures == 0 ? "all checks passed" : failures + " checks FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void await(java.io.InputStream in, String wanted) throws IOException {
        var seen = new StringBuilder();
        while (seen.indexOf(wanted) < 0) {
            int b = in.read();
            if (b < 0) throw new IOException("the stream ended before " + wanted);
            seen.append((char) b);
        }
    }

    private static String expect(String method, String path, String body, int status, String contains, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:8080" + path)).timeout(Duration.ofSeconds(10))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) request.headers(headers);
        else if (body != null) request.header("Content-Type", "application/json");
        var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        boolean right = response.statusCode() == status && response.body().contains(contains);
        if (!right) failures++;
        System.out.println((right ? "ok    " : "FAIL  ") + method + " " + path + (right ? "" : ": " + response.statusCode() + " "
                + response.body().substring(0, Math.min(200, response.body().length()))));
        return response.body();
    }
}
