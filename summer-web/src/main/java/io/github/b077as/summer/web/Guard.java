package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.SocketHandler;

/**
 * Decides who may reach what; {@code summer-security} provides it. The router gives it the path segments it routes by,
 * percent-decoded, so there is no second reading of a path to disagree with.
 */
public interface Guard {
    /** Runs around the filters and the route: find out who is calling, then call {@code next.proceed()}. */
    void around(Exchange exchange, String[] path, Filter.Next next) throws Exception;

    /** Called before a route or a static file is served. Throws {@link Unauthorized} or {@link Forbidden}. */
    void check(Access access, String[] path) throws Exception;

    /**
     * Called instead of {@link #check} for the file behind a directory, once the directory itself, {@code asked}, was let
     * through. Throws if {@code file} is closed by something said about it that comes before what opened the directory. A
     * guard with rules about paths implements it; without, only the name that was asked for counts.
     */
    default void checkIndex(String[] asked, String[] file) throws Exception { }

    /**
     * The handler to use for a socket opened by {@code request}, after {@link #check} let it through: the place to keep the
     * caller known while the socket is open.
     */
    default SocketHandler protect(SocketHandler handler, Request request, Access access, String[] path) { return handler; }

    /** Told that a caller was not allowed to send or follow {@code what} on an open socket. Routes report themselves. */
    default void refused(String what) { }

    /** Told about each further {@link Site}, before its routes. */
    default void site(String name) { }

    /** Told about each route as it is registered; {@link CurrentSite} says for which site. */
    default void declare(Method method, String path, Access access) { }
}
