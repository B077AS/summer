package sample;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Provide;

import java.time.Clock;

/** For types that are not ours to annotate. */
@Module
public class Factories {
    @Provide
    static Clock clock() {
        return Clock.systemUTC();
    }
}
