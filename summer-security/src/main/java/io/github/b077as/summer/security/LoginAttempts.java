package io.github.b077as.summer.security;

/**
 * Slows down password guessing. The default counts in memory, so each instance counts for itself; {@code security.store=database} or {@code redis} counts
 * for all of them together.
 * <p>
 * A browser that has logged in before carries a device cookie. Its guesses are counted on their own, so that strangers who
 * run up the limit of a login do not lock its owner out there.
 */
public interface LoginAttempts {
    /**
     * Called before a password is checked, and counts the attempt, so that parallel guesses cannot slip past.
     *
     * @param login   what was typed, in lower case and without accents, at most 256 characters
     * @param address the client's IPv4 address, or the /64 of its IPv6 address
     * @param device  the hash of the browser's device cookie, or null; trusted only if {@link #succeeded} saw it with this login
     * @return 0 to go on, or for how many seconds this caller has to wait
     */
    long attempt(String login, String address, String device);

    /** The attempt turned out right: remember this device for this login. */
    void succeeded(String login, String address, String device);
}
