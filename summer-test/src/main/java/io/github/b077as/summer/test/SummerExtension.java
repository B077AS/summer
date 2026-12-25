package io.github.b077as.summer.test;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.junit.platform.commons.support.AnnotationSupport;

/** Behind {@link SummerTest}. */
public final class SummerExtension implements ParameterResolver {
    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace.create(SummerExtension.class);

    /** JUnit creates it. */
    public SummerExtension() { }

    /** Closed by JUnit when the test that asked for it ends. */
    private record Running(Container app, boolean server) implements AutoCloseable {
        @Override public void close() { app.close(); }
    }

    @Override public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
        if (!(parameter.getDeclaringExecutable() instanceof java.lang.reflect.Method)) return false;
        Class<?> type = parameter.getParameter().getType();
        // what the application does not have is for others: the arguments of a @ParameterizedTest, a TestInfo
        return type == Container.class || type == TestClient.class || running(context).app().has(type);
    }

    @Override public Object resolveParameter(ParameterContext parameter, ExtensionContext context) {
        Running running = running(context);
        Class<?> type = parameter.getParameter().getType();
        if (type == Container.class) return running.app();
        if (type == TestClient.class) {
            return running.server()
                    ? TestClient.to(running.app().get(WebServer.class).port().orElseThrow())
                    : TestClient.to(running.app());
        }
        return running.app().get(type);
    }

    private static Running running(ExtensionContext context) {
        return context.getStore(NAMESPACE).computeIfAbsent("app", key -> start(context.getRequiredTestClass()), Running.class);
    }

    private static Running start(Class<?> test) {
        SummerTest settings = AnnotationSupport.findAnnotation(test, SummerTest.class).orElseThrow();
        Summer.Builder builder = Summer.builder(settings.value()).property("server.port", "0").property("server.enabled", String.valueOf(settings.server()));
        for (String property : settings.properties()) {
            int eq = property.indexOf('=');
            if (eq < 0) throw new IllegalArgumentException("@SummerTest properties are key=value, not " + property);
            builder.property(property.substring(0, eq), property.substring(eq + 1));
        }
        return new Running(builder.start(), settings.server());
    }
}
