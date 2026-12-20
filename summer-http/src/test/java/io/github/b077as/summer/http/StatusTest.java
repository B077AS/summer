package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StatusTest {
    @Test void lookupAndText() {
        assertEquals(404, Status.NOT_FOUND.code());
        assertEquals("Not Found", Status.NOT_FOUND.reason());
        assertEquals("404 Not Found", Status.NOT_FOUND.line());
        assertSame(Status.IM_A_TEAPOT, Status.of(418));
        assertSame(Status.CONTENT_TOO_LARGE, Status.of(413));
        assertNull(Status.of(299));
        assertNull(Status.of(99));
        assertNull(Status.of(600));
        assertThrows(IllegalArgumentException.class, () -> Status.require(299));
    }

    @Test void everyEntryIsConsistent() {
        for (Status s : Status.values()) {
            assertSame(s, Status.of(s.code()), s.name());
            assertFalse(s.reason().isBlank(), s.name());
            assertTrue(s.code() >= 100 && s.code() < 600, s.name());
            assertEquals(s.code() + " " + s.reason(), s.line());
        }
    }

    @Test void categories() {
        assertEquals(Status.Category.INFORMATIONAL, Status.CONTINUE.category());
        assertEquals(Status.Category.SUCCESS, Status.OK.category());
        assertEquals(Status.Category.REDIRECTION, Status.FOUND.category());
        assertEquals(Status.Category.CLIENT_ERROR, Status.NOT_FOUND.category());
        assertEquals(Status.Category.SERVER_ERROR, Status.BAD_GATEWAY.category());
        assertTrue(Status.CREATED.isSuccess() && !Status.CREATED.isError());
        assertTrue(Status.TOO_MANY_REQUESTS.isClientError() && Status.TOO_MANY_REQUESTS.isError());
        assertTrue(Status.SERVICE_UNAVAILABLE.isServerError() && Status.SERVICE_UNAVAILABLE.isError());
        assertTrue(Status.SEE_OTHER.isRedirect());
    }

    @Test void bodyRules() {
        assertTrue(Status.OK.allowsBody());
        assertFalse(Status.NO_CONTENT.allowsBody());
        assertFalse(Status.NOT_MODIFIED.allowsBody());
        assertFalse(Status.CONTINUE.allowsBody());
        assertTrue(Status.NOT_FOUND.allowsBody());
    }

    @Test void theEngineUsesTheSameTable() {
        assertEquals("Content Too Large", ResponseWriter.reason(413));
        assertEquals("Success", Status.reasonOf(299));
        assertEquals(204, new Response().status(Status.NO_CONTENT).status());
        assertThrows(IllegalArgumentException.class, () -> new Response().status(Status.CONTINUE), "1xx is engine-managed");
    }
}
