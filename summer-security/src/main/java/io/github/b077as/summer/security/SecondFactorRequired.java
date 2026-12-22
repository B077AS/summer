package io.github.b077as.summer.security;

import io.github.b077as.summer.web.Unauthorized;

/**
 * The password was right and the user has a second factor: there is no session yet. {@link Sessions#loginCode} finishes
 * the login. An application with its own sign-in route catches this and answers without an error, so that the cookie
 * that was set reaches the browser.
 */
public class SecondFactorRequired extends Unauthorized {
    private static final long serialVersionUID = 1L;

    SecondFactorRequired() { super("a code is required"); }
}
