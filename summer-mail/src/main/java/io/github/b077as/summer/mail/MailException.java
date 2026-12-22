package io.github.b077as.summer.mail;

/**
 * A message that did not go out. {@link #permanent()} means that sending the same again will fail the same way, such as an
 * address the server does not take; anything else is worth another try.
 */
public class MailException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final boolean permanent;

    MailException(String message, boolean permanent) {
        super(message);
        this.permanent = permanent;
    }

    MailException(String message, Throwable cause) {
        super(message, cause);
        this.permanent = false;
    }

    public boolean permanent() { return permanent; }
}
