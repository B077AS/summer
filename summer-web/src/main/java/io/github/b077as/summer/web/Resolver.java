package io.github.b077as.summer.web;

/**
 * Teaches routes a parameter type: a component implementing {@code Resolver<Tenant>} supplies every {@code Tenant}
 * parameter. Wired at build time; one resolver per type.
 */
@FunctionalInterface
public interface Resolver<T> {
    T resolve(Call call) throws Exception;
}
