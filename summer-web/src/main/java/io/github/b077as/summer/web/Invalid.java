package io.github.b077as.summer.web;

import java.util.List;

/** 400 with every field that broke a constraint. */
public class Invalid extends BadRequest {
    private static final long serialVersionUID = 1L;

    public record Violation(String field, String message) { }

    private final transient List<Violation> violations;

    public Invalid(List<Violation> violations) {
        super("validation failed");
        this.violations = List.copyOf(violations);
    }

    public List<Violation> violations() { return violations; }
}
