package io.github.b077as.summer.http;

import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** The {@code Date:} header line, formatted once per second (formatting per response would dominate a hello-world profile). */
final class HttpDate {
    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);   // dd: HTTP-date has a 2-digit day
    private static volatile byte[] line = build();

    static {
        Thread t = Thread.ofPlatform().daemon().name("summer-http-date").unstarted(() -> {
            while (true) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                try { line = build(); } catch (Throwable late) { }   // out of memory, say: the date is late, not stopped for good
            }
        });
        t.start();
    }

    /** {@code Date: ...\r\n} */
    static byte[] headerLine() { return line; }

    private static byte[] build() {
        return ("date: " + FMT.format(ZonedDateTime.now(ZoneOffset.UTC)) + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private HttpDate() {}
}
