package io.github.b077as.summer.redis;

import io.github.b077as.summer.core.RedisLink;

/**
 * Redis could not be reached, did not answer in time, or refused a command. After a broken connection or a timeout nobody
 * knows whether the command was carried out: it is not sent again.
 */
public class RedisException extends RedisLink.Failure {
    private static final long serialVersionUID = 1L;

    public RedisException(String message) { super(message); }

    public RedisException(String message, Throwable cause) { super(message, cause); }
}
