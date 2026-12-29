package io.github.b077as.summer.core;

/**
 * Published once, when the application has started: every {@link PostInit} method has run, the web server listens and the jobs run.
 * {@snippet :
 * @On
 * void warmUp(Started event) {
 *     prices.load();
 * }
 * }
 * What must be right before the first request comes in belongs in {@link PostInit}. A listener that throws stops the application;
 * one that is {@code @On(async = true)} only logs it.
 */
public record Started() { }
