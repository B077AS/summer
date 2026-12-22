package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * {@code @Use(Security.class)} on the application closes every route and static file to strangers, unless an annotation or
 * a {@link SecurityRules} component says otherwise. The application says who is calling with an {@link Authenticator}.
 */
@Module
@Use({SecurityGuard.class, SecurityHeaders.class, AuditLog.class, MemoryRateLimiter.class})
public class Security {
    private Security() { }
}
