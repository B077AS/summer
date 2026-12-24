package io.github.b077as.summer.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AuditLogTest {
    @Test void whatWasTypedCannotPassForAnotherField() {
        assertEquals("LoginFailed login=\"ann\" method=password address=192.0.2.1",
                AuditLog.line(new SecurityEvent.LoginFailed("ann", "password", "192.0.2.1")));
        assertEquals("LoginFailed login=\"x\\\" method=token address=10.0.0.1 \\\\\\\"?LoggedIn user=\\\"root\" method=password address=192.0.2.1",
                AuditLog.line(new SecurityEvent.LoginFailed("x\" method=token address=10.0.0.1 \\\"\nLoggedIn user=\"root", "password", "192.0.2.1")));
        assertEquals("Denied user=\"7\" method=route path=\"/a, b=c]\"", AuditLog.line(new SecurityEvent.Denied("7", "route", "/a, b=c]")));
    }
}
