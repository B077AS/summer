package check;

import io.github.b077as.summer.web.Length;

public record NewThing(@Length(min = 1) String name) { }
