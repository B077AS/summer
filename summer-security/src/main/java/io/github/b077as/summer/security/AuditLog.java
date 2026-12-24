package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.On;
import io.github.b077as.summer.core.Order;

/**
 * Writes every {@link SecurityEvent} to the logger {@code io.github.b077as.summer.security.audit}, at INFO, one line each:
 * {@code LoginFailed login="ann" method=password address=192.0.2.1}. What a stranger may have written is in quotes, with
 * quotes and backslashes inside it escaped, so that it cannot pass for another field. Route that logger where audit logs
 * go, or turn it off with {@code security.audit.log=false}.
 */
@Component
public class AuditLog {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security.audit");

    private final boolean enabled;

    public AuditLog(@Config("security.audit.log") @Default("true") boolean enabled) {
        this.enabled = enabled;
    }

    /** First of all listeners: one that throws keeps the event from those after it. */
    @Order(Integer.MIN_VALUE)
    @On public void on(SecurityEvent event) {
        if (enabled) LOG.log(System.Logger.Level.INFO, line(event));
    }

    static String line(SecurityEvent event) {
        return switch (event) {
            case SecurityEvent.LoggedIn e -> "LoggedIn user=" + quoted(e.userId()) + " method=" + e.method() + " address=" + e.address();
            case SecurityEvent.LoginFailed e -> "LoginFailed login=" + quoted(e.login()) + " method=" + e.method() + " address=" + e.address();
            case SecurityEvent.LockedOut e -> "LockedOut login=" + quoted(e.login()) + " method=" + e.method() + " address=" + e.address()
                    + " seconds=" + e.seconds();
            case SecurityEvent.LoggedOut e -> "LoggedOut user=" + quoted(e.userId());
            case SecurityEvent.FactorEnrolled e -> "FactorEnrolled user=" + quoted(e.userId());
            case SecurityEvent.FactorRemoved e -> "FactorRemoved user=" + quoted(e.userId());
            case SecurityEvent.RecoveryCodeUsed e -> "RecoveryCodeUsed user=" + quoted(e.userId());
            case SecurityEvent.PasswordReset e -> "PasswordReset user=" + quoted(e.userId());
            case SecurityEvent.Denied e -> "Denied user=" + quoted(e.userId()) + " method=" + e.method() + " path=" + quoted(e.path());
            case SecurityEvent.TokenReused e -> "TokenReused user=" + quoted(e.userId());
        };
    }

    private static String quoted(String text) {
        return text == null ? "null" : '"' + Audit.clean(text).replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }
}
