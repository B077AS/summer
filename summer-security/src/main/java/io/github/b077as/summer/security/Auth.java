package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Caches;
import io.github.b077as.summer.core.Task;
import io.github.b077as.summer.web.Forbidden;
import io.github.b077as.summer.web.Unauthorized;

import java.util.concurrent.Callable;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The current caller, anywhere in the code that handles a request, child tasks of a structured scope included. A thread
 * started any other way has no caller: hand it the {@link User} and use {@link #as}.
 * <p>
 * The user is looked up the first time something asks, once per request, and every later call returns that same object. A
 * request where nothing asks costs no lookup.
 */
public final class Auth {
    private static final ScopedValue<Caller> CURRENT = ScopedValue.newInstance();

    private Auth() { }

    /** Null when nobody is logged in. */
    public static User userOrNull() {
        Caches.refuse("Auth was asked who is calling");
        return CURRENT.isBound() ? CURRENT.get().user() : null;
    }

    /** Throws {@link Unauthorized} when nobody is logged in. */
    public static User user() {
        User user = userOrNull();
        if (user == null) throw new Unauthorized("login required");
        return user;
    }

    /** The current user as the application's own type. */
    public static <T extends User> T user(Class<T> type) { return type.cast(user()); }

    public static String id() { return user().id(); }

    public static boolean is(String role) {
        User user = userOrNull();
        return user != null && user.roles().contains(role);
    }

    public static boolean can(String permission) {
        User user = userOrNull();
        return user != null && user.permissions().contains(permission);
    }

    /** Throws {@link Unauthorized} for a stranger and {@link Forbidden} for a user without the role. */
    public static void require(String role) {
        if (!user().roles().contains(role)) throw new Forbidden("not allowed");
    }

    /** Runs the task as this user (null: as a stranger). For background work and tests. */
    public static void as(User user, Task task) throws Exception {
        with(new Caller(null, user), task);
    }

    /** Runs the task for a caller that {@code lookup} finds if anything asks. */
    static void lookingUp(Callable<? extends User> lookup, Task task) throws Exception {
        with(new Caller(lookup, null), task);
    }

    private static void with(Caller caller, Task task) throws Exception {
        ScopedValue.where(CURRENT, caller).<Void, Exception>call(() -> {
            task.run();
            return null;
        });
    }

    static boolean bound() { return CURRENT.isBound(); }

    /** One request's caller: unknown until asked for, then fixed, a failed lookup included. */
    private static final class Caller {
        private final ReentrantLock lock = new ReentrantLock();   // child tasks may ask at the same time
        private Callable<? extends User> lookup;                  // null once it has run
        private User user;
        private Exception failure;

        Caller(Callable<? extends User> lookup, User user) {
            this.lookup = lookup;
            this.user = user;
        }

        User user() {
            lock.lock();
            try {
                if (lookup != null) {
                    Callable<? extends User> once = lookup;
                    lookup = null;   // first, so that a lookup which asks who is calling gets "nobody", not a loop
                    try {
                        user = once.call();
                    } catch (Exception e) {
                        failure = e;
                    }
                }
                if (failure != null) throw Caller.<RuntimeException>unchecked(failure);
                return user;
            } finally {
                lock.unlock();
            }
        }

        /** Rethrows as it was, so a {@code @Catch} for the lookup's own exception still sees it. */
        @SuppressWarnings("unchecked")
        private static <E extends Exception> E unchecked(Exception e) throws E { throw (E) e; }
    }
}
