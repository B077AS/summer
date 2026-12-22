package io.github.b077as.summer.mail;

/**
 * For a server that takes OAuth2 access tokens instead of a password (Gmail, Microsoft 365): a component of this type is
 * asked for one, for {@code mail.user}, each time a connection is opened. Getting and refreshing it is the application's.
 */
public interface MailToken {
    String token() throws Exception;
}
