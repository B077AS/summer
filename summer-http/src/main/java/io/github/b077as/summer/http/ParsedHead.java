package io.github.b077as.summer.http;

/** Result of parsing a request head. */
final class ParsedHead {
    Method method;
    String target;
    String rawPath;
    String rawQuery;
    boolean http10;
    final Headers headers = new Headers();
    long contentLength = -1;      // -1 = no Content-Length header
    boolean mayBeLarge;           // set before parsing: the caller decides about a Content-Length over the limit
    boolean chunked;
    boolean keepAlive;
    boolean keepAliveToken;        // Connection: keep-alive was present
    boolean closeToken;            // Connection: close was present (in any Connection header)
    String absoluteAuthority;      // authority of an absolute-form target, to be checked against Host
    boolean expectContinue;
    int length;                    // bytes consumed by the head, including the blank line
}
