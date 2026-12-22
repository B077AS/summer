package io.github.b077as.summer.openapi;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * {@code @Use(OpenApi.class)}: the build describes every route, and the application serves the description at
 * {@code /openapi.json} and Swagger UI at {@code /docs}. Like any route without an annotation, both are closed to strangers
 * when the application uses security.
 * <p>
 * The text comes from Javadoc, from files under {@code src/main/resources/api-docs/}, and from {@link DocsFor} types.
 * Properties: {@code openapi.enabled}, {@code openapi.title}, {@code openapi.version}.
 */
@Module
@Use(ApiDocs.class)
public class OpenApi {
    private OpenApi() { }
}
