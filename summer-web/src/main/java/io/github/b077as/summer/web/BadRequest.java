package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Status;

/** 400. */
public class BadRequest extends HttpError {
    private static final long serialVersionUID = 1L;

    public BadRequest(String detail) { super(Status.BAD_REQUEST, detail); }
}
