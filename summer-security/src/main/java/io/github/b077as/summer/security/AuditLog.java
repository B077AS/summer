package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.On;

/**
 * Writes every {@link SecurityEvent} to the logger {@code io.github.b077as.summer.security.audit}, at INFO. Route that
 * logger where audit logs go, or turn it off with {@code security.audit.log=false}.
 */
@Component
public class AuditLog {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security.audit");

    private final boolean enabled;

    public AuditLog(@Config("security.audit.log") @Default("true") boolean enabled) {
        this.enabled = enabled;
    }

    @On public void on(SecurityEvent event) {
        if (enabled) LOG.log(System.Logger.Level.INFO, event.toString());
    }
}
