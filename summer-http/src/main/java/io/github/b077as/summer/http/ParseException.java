package io.github.b077as.summer.http;

/** A malformed or over-limit request. Carries the status to answer with; always followed by closing the connection. No stack trace: these are cheap and attacker-triggerable. */
final class ParseException extends Exception {
    private static final long serialVersionUID = 1L;

    final int status;

    ParseException(int status, String reason) {
        super(reason, null, false, false);
        this.status = status;
    }
}
