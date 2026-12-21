package io.github.b077as.summer.http;

/** A header block that cannot be decoded. The tables of the two ends are then out of step: the connection has to end. */
final class HpackException extends Exception {
    private static final long serialVersionUID = 1L;
    private final boolean tooLarge;

    HpackException(String message) { this(message, false); }

    HpackException(String message, boolean tooLarge) {
        super(message, null, false, false);
        this.tooLarge = tooLarge;
    }

    /** True if the block is well formed but over our limits. */
    boolean tooLarge() { return tooLarge; }
}
