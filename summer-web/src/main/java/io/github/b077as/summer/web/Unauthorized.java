package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Status;

/** 401. */
public class Unauthorized extends HttpError {
    private static final long serialVersionUID = 1L;

    public Unauthorized(String detail) { super(Status.UNAUTHORIZED, detail); }
}
