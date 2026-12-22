package io.github.b077as.summer.security;

/** A component that sends strangers somewhere to log in: that path has to be open to them. {@link FormLogin} is one. */
public interface LoginPage {
    /** The path, starting with {@code /}, or empty for none. */
    String loginPage();
}
