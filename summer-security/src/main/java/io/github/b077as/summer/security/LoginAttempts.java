package io.github.b077as.summer.security;

/**
 * Slows down password guessing. The default counts in memory, so each instance counts for itself; implement this over a
 * shared store when there are several.
 */
public interface LoginAttempts {
    /**
     * Called before a password is checked, and counts the attempt, so that parallel guesses cannot slip past.
     *
     * @param login   what was typed, in lower case, at most 256 characters
     * @param address the client's IPv4 address, or the /64 of its IPv6 address
     * @return 0 to go on, or for how many seconds this caller has to wait
     */
    long attempt(String login, String address);

    /** The attempt turned out right. */
    void succeeded(String login, String address);
}
