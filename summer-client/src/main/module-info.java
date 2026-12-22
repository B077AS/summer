/** Calling other services over HTTP/1.1 and HTTP/2, with a choice of the library that does it. */
module io.github.b077as.summer.client {
    requires transitive io.github.b077as.summer.web;
    requires java.net.http;
    // optional: an application that uses one of these transports requires the library in its own module-info
    requires static okhttp3;
    requires static org.apache.httpcomponents.client5.httpclient5;
    requires static org.apache.httpcomponents.core5.httpcore5;
    requires static org.apache.httpcomponents.core5.httpcore5.h2;

    exports io.github.b077as.summer.client;
}
