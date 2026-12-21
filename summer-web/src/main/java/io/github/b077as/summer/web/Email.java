package io.github.b077as.summer.web;

import java.lang.annotation.*;

/** Looks like an e-mail address. Only sending mail to it proves that it is one. */
@Target(ElementType.TYPE_USE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Email { }
