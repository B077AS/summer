package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Status;

/** 409. */
public class Conflict extends HttpError {
    private static final long serialVersionUID = 1L;

    public Conflict(String detail) { super(Status.CONFLICT, detail); }
}
