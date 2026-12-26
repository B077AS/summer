package check;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.On;
import io.github.b077as.summer.scheduler.Every;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class Work {
    final AtomicInteger repeated = new AtomicInteger();
    final Set<String> once = ConcurrentHashMap.newKeySet();

    final Set<String> moves = ConcurrentHashMap.newKeySet();

    @Every("1s") void repeat() { repeated.incrementAndGet(); }

    @On void moved(Moved event) { moves.add(event.to() + " " + event.steps().getFirst().y()); }
}
