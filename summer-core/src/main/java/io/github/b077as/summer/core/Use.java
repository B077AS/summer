package io.github.b077as.summer.core;

import java.lang.annotation.*;

/**
 * Imports components, modules or configuration types from a library. Nothing in a jar is picked up unless it is named here.
 * It may stand on the application or, so that the application stays short, on a class of its own that the application names:
 * {@snippet :
 * @App
 * @Use(Modules.class)
 * public class NotesApp {
 * }
 *
 * @Use({
 *         ServerModule.class,
 *         Database.class
 * })
 * public class Modules {
 * }
 * }
 */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Use { Class<?>[] value(); }
