package io.github.b077as.summer.pages;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * What every page may show without being given it, such as the version in the menu:
 *
 * <pre>{@code
 * @EveryPage("site")
 * public class SiteInfo {
 *     public String version() {
 *         return "1.4.0";
 *     }
 * }
 * }</pre>
 *
 * Templates and their components then write {@code {site.version}}, and a name that is not there does not compile. The class is
 * a component, or a {@code @Config} record whose settings the pages show. A method is called when a page shows it, each time it
 * does: keep it as quick as a field.
 */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface EveryPage {
    /** Its name in templates. No attribute of a page, parameter of a component or {@code sm-each} variable may have the same. */
    String value();
}
