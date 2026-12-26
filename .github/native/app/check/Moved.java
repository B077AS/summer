package check;

import io.github.b077as.summer.core.Shared;

import java.util.List;

@Shared
public record Moved(String to, List<Step> steps) {
    public record Step(int x, int y) { }
}
