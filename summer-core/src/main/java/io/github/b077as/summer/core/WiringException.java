package io.github.b077as.summer.core;

/** The application could not be built or started. */
public final class WiringException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public WiringException(String message) { super(message); }

    public WiringException(String message, Throwable cause) { super(message, cause); }
}
