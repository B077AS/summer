package io.github.b077as.summer.core;

import java.lang.annotation.*;

/**
 * Marks the application class. The processor generates {@code <Name>Wiring} next to it, containing every component and module
 * compiled together with it plus whatever {@link Use} imports. {@link Summer#run(String...)} starts it.
 */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface App { }
