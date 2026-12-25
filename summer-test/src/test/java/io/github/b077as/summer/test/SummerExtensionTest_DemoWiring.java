package io.github.b077as.summer.test;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Wiring;

/** What the build would write for {@code Demo}. */
public final class SummerExtensionTest_DemoWiring implements Wiring {
    /** Called by the container. */
    public SummerExtensionTest_DemoWiring() { }

    @Override public void wire(Container container) { container.add("greeter", new SummerExtensionTest.Greeter("hello"), SummerExtensionTest.Greeter.class); }
}
