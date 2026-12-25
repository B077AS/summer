package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class InProcessTest {
    @Test void callsTheHandlerWithoutASocket() {
        Handler h = x -> x.response().status(201).header("X-Seen", x.request().headers().first("X-In"))
                .text(x.request().method() + " " + x.request().rawPath() + "|" + x.request().rawQuery() + "|" + x.request().bodyText());
        InProcess.Result r = InProcess.post("/a/b?c=d").header("X-In", "yes").body("payload").send(h);
        assertEquals(201, r.status());
        assertEquals("POST /a/b|c=d|payload", r.text());
        assertEquals("yes", r.header("x-seen"));
    }

    @Test void exceptionsBecomeAGeneric500LikeTheRealServer() {
        InProcess.Result r = InProcess.get("/").send(x -> { throw new IllegalStateException("do not leak me"); });
        assertEquals(500, r.status());
        assertEquals("Internal Server Error", r.text());
    }

    @Test void headHasNoBody() {
        assertEquals(0, InProcess.request(Method.HEAD, "/").send(x -> x.response().text("hello")).body().length);
    }

    @Test void whatCannotHaveABodyHasNoneHereEither() {
        for (int status : new int[] {204, 304}) {
            assertEquals("", InProcess.get("/").send(x -> x.response().status(status).text("hello")).text());
        }
    }

    @Test void targetMustBeOriginForm() {
        assertThrows(IllegalArgumentException.class, () -> InProcess.get("no-slash"));
    }
}
