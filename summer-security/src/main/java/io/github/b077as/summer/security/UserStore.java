package io.github.b077as.summer.security;

import java.util.Optional;

/**
 * Where the application's users are. The one thing to write for logins:
 *
 * <pre>{@code
 * @Component
 * class Accounts implements UserStore {
 *     public Optional<Account> byId(String id) {
 *         return repo.findById(id);
 *     }
 *
 *     public Optional<Account> byLogin(String email) {
 *         return repo.findByEmail(email);
 *     }
 * }
 * }</pre>
 */
public interface UserStore {
    Optional<? extends User> byId(String id);

    /** By what is typed into the login form. */
    Optional<? extends User> byLogin(String login);

    /**
     * Called after a login whose stored hash is weaker than what {@link Passwords#hash} makes today, with a new hash of the
     * same password. Save it to move old accounts over; the default keeps the old one. Save it only over the old hash, so
     * that a password changed at this very moment stays changed:
     * {@code update account set password_hash = :hash where id = :id and password_hash = :old}, the old one being
     * {@code user.passwordHash()}.
     */
    default void rehashed(User user, String hash) { }

    /** Save the hash of a new password. Needed by {@link PasswordReset} only. */
    default void passwordChanged(User user, String hash) {
        throw new UnsupportedOperationException("override UserStore.passwordChanged to let passwords be reset");
    }
}
