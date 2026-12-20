package io.github.b077as.summer.http;

/** One request and the response being built for it. */
public final class Exchange {
    private final Request request;
    private final Response response = new Response();

    Exchange(Request request) { this.request = request; }

    public Request request() { return request; }
    public Response response() { return response; }
}
