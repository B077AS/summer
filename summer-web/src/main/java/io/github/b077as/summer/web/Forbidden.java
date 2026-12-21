package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Status;

/** 403. */
public class Forbidden extends HttpError {
    private static final long serialVersionUID = 1L;

    public Forbidden(String detail) { super(Status.FORBIDDEN, detail); }
}
