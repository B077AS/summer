package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Status;

/** 404. */
public class NotFound extends HttpError {
    private static final long serialVersionUID = 1L;

    public NotFound(String detail) { super(Status.NOT_FOUND, detail); }
}
