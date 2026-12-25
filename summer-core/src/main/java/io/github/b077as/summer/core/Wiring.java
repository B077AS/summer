package io.github.b077as.summer.core;

/** Implemented by the class that the build generates for an {@link App}, {@code <App>Wiring}. Nobody has to name it. */
public interface Wiring {
    void wire(Container container) throws Exception;
}
