package io.github.b077as.summer.pages;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.Filter;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.time.ZoneId;

/** The two scripts (public files, so no route and no access rule), the time zone, and redirects for script requests. */
@Component
public class PageFilter implements Filter {
    static final ScopedValue<ZoneId> ZONE = ScopedValue.newInstance();

    private final ZoneId zone;
    private final byte[] htmx = read("htmx.min.js");
    private byte[] script = read("pages.js");

    /** New with every start: a page that sees another one reloads itself. */
    private final byte[] boot = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
    private final boolean dev;

    public PageFilter(@Config("pages.zone") @Default("") String zone, @Config("pages.dev") @Default("false") boolean dev) {
        this.zone = zone.isEmpty() ? ZoneId.systemDefault() : ZoneId.of(zone);
        this.dev = dev;
        if (dev) {
            byte[] reload = read("reload.js");
            byte[] both = Arrays.copyOf(script, script.length + reload.length);
            System.arraycopy(reload, 0, both, script.length, reload.length);
            this.script = both;
        }
    }

    @Override public void filter(Exchange exchange, Next next) throws Exception {
        var request = exchange.request();
        byte[] file = switch (request.rawPath()) {
            case "/summer/htmx.js" -> htmx;
            case "/summer/pages.js" -> script;
            case "/summer/boot" -> dev ? boot : null;
            default -> null;
        };
        if (file != null && (request.method() == Method.GET || request.method() == Method.HEAD)) {
            exchange.response().contentType("text/javascript; charset=utf-8")
                    .setHeader("Cache-Control", dev ? "no-store" : "public, max-age=3600").body(file);
            return;
        }
        ScopedValue.where(ZONE, zone).<Void, Exception>call(() -> {
            next.proceed();
            return null;
        });
        var response = exchange.response();
        boolean scripted = request.headers().first("HX-Request") != null || request.headers().first("Summer-Modal") != null;
        String location = response.headers().first("Location");
        if (scripted && response.status() == Status.SEE_OTHER.code() && location != null) {
            // a script request follows a 303 itself and would put the other page inside this one
            response.setHeader("HX-Redirect", location).status(Status.NO_CONTENT).body((byte[]) null);
        }
    }

    private static byte[] read(String name) {
        try (InputStream in = PageFilter.class.getResourceAsStream(name)) {
            if (in == null) throw new IllegalStateException("missing from the jar: " + name);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
