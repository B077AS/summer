package io.github.b077as.summer.security;

/** Rules by path, for what annotations cannot say: static files, whole areas. At most one component of this type. */
@FunctionalInterface
public interface SecurityRules {
    void rules(Rules rules);
}
