package io.github.b077as.summer.security;

/**
 * What happened, for an audit log. Listen with {@code @On}, to one kind or to all of them:
 *
 * <pre>{@code
 * @On
 * void audit(SecurityEvent event) {
 *     log.info(event.toString());
 * }
 * }</pre>
 *
 * {@code method} is {@code password} (form login), {@code basic}, {@code token}, {@code api-key}, {@code openid} or {@code confirm}. {@code login} is what a
 * stranger typed, with control characters replaced: treat it as data. No event holds a password, key or token. A listener
 * that throws is logged and changes nothing.
 */
public sealed interface SecurityEvent {
    record LoggedIn(String userId, String method, String address) implements SecurityEvent { }

    record LoginFailed(String login, String method, String address) implements SecurityEvent { }

    /** Turned away without looking at the password. */
    record LockedOut(String login, String method, String address, long seconds) implements SecurityEvent { }

    record LoggedOut(String userId) implements SecurityEvent { }

    record FactorEnrolled(String userId) implements SecurityEvent { }

    record FactorRemoved(String userId) implements SecurityEvent { }

    record RecoveryCodeUsed(String userId) implements SecurityEvent { }

    record PasswordReset(String userId) implements SecurityEvent { }

    /** Logged in, but not allowed to do this; {@code method} is {@code message} for one on an open socket. */
    record Denied(String userId, String method, String path) implements SecurityEvent { }

    /** A refresh token was presented a second time: somebody holds a copy. Its whole login has been ended. */
    record TokenReused(String userId) implements SecurityEvent { }
}
