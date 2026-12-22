package io.github.b077as.summer.security;

/**
 * How a password-reset token reaches its owner: mail, SMS. The application writes it for {@link PasswordReset}. The token
 * goes into a link to the application's own page, which posts it with the new password to {@code /password/reset}. Build
 * that link from a configured address, never from the request's {@code Host}, and keep the token out of logs.
 */
public interface ResetMessages {
    /** Called on a thread of its own: it may take its time, and what it throws is logged. */
    void send(User user, String token) throws Exception;
}
