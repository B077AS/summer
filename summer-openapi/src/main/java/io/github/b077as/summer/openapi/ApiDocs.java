package io.github.b077as.summer.openapi;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Get;
import io.github.b077as.summer.web.NotFound;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Serves the description the build wrote, and Swagger UI to read it with. Nothing is loaded from another site. */
@Controller
@Hidden
public class ApiDocs {
    /** Swagger UI styles elements inline; everything else comes from this application. */
    private static final String POLICY = "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
            + "object-src 'none'; base-uri 'none'; frame-ancestors 'none'";
    private static final byte[] PAGE = ("""
            <!DOCTYPE html>
            <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
            <title>API</title><link rel="stylesheet" href="docs/swagger-ui.css"></head>
            <body><div id="ui"></div><script src="docs/swagger-ui-bundle.js"></script><script src="docs/init.js"></script></body></html>
            """).getBytes(StandardCharsets.UTF_8);
    // no validator: by default the page would send the description to swagger.io
    private static final byte[] INIT = "SwaggerUIBundle({url: 'openapi.json', dom_id: '#ui', validatorUrl: null, deepLinking: true});\n"
            .getBytes(StandardCharsets.UTF_8);

    private final boolean enabled;
    private final String title;
    private final String version;
    private volatile byte[] spec;

    public ApiDocs(@Config("openapi.enabled") @Default("true") boolean enabled, @Config("openapi.title") @Default("") String title,
                   @Config("openapi.version") @Default("") String version) {
        this.enabled = enabled;
        this.title = title;
        this.version = version;
    }

    /** For the generated wiring: the description of this application. */
    @SuppressWarnings("unchecked")
    public void load(InputStream description) {
        if (description == null) throw new IllegalStateException("the API description is not on the class path: build the application again");
        try (description) {
            byte[] bytes = description.readAllBytes();
            if (!title.isEmpty() || !version.isEmpty()) {
                Json77 json = Json77.builder().build();
                Map<String, Object> all = (Map<String, Object>) json.read(new String(bytes, StandardCharsets.UTF_8), Object.class);
                Map<String, Object> info = (Map<String, Object>) all.get("info");
                if (!title.isEmpty()) info.put("title", title);
                if (!version.isEmpty()) info.put("version", version);
                bytes = json.write(all).getBytes(StandardCharsets.UTF_8);
            }
            spec = bytes;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Get("/openapi.json")
    public void description(Response response) { send(response, "application/json", spec); }

    @Get("/docs")
    public void page(Response response) {
        send(response, "text/html; charset=utf-8", PAGE);
        response.setHeader("Content-Security-Policy", POLICY);
    }

    @Get("/docs/{file}")
    public void asset(String file, Response response) {
        switch (file) {
            case "init.js" -> send(response, "text/javascript; charset=utf-8", INIT);
            case "swagger-ui-bundle.js" -> send(response, "text/javascript; charset=utf-8", resource(file));
            case "swagger-ui.css" -> send(response, "text/css; charset=utf-8", resource(file));
            default -> throw new NotFound("no such resource");
        }
    }

    private void send(Response response, String type, byte[] body) {
        if (!enabled) throw new NotFound("no such resource");
        response.status(Status.OK).contentType(type).body(body);
    }

    private static byte[] resource(String name) {
        try (InputStream in = ApiDocs.class.getResourceAsStream("ui/" + name)) {
            if (in == null) throw new IllegalStateException("Swagger UI is missing from the summer-openapi jar: " + name);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
