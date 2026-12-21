package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Exchange;

/**
 * Runs around every request of an application with controllers; a component of this type is picked up, lowest
 * {@code @Order} first. Call {@code next.proceed()} to go on, or fill the response (or throw) to stop. After
 * {@code proceed()} the response is final, error answers included.
 */
@FunctionalInterface
public interface Filter {
    @FunctionalInterface
    interface Next {
        void proceed() throws Exception;
    }

    void filter(Exchange exchange, Next next) throws Exception;
}
