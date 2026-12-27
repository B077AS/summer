package check;

import io.github.b077as.summer.core.Cached;
import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.redis.Redis;
import io.github.b077as.summer.redis.Values;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Records that only Redis sees: no route names them. */
@Component
public class Baskets {
    public record Line(String name, int count) { }

    public record Basket(List<Line> items) { }

    public record Offer(int id, List<Line> lines) { }

    final AtomicInteger loaded = new AtomicInteger();
    private final Values<Basket> baskets;

    public Baskets(Redis redis) { baskets = redis.values("basket", Basket.class, Duration.ofMinutes(1)); }

    Basket add(String who, String what) {
        return baskets.update(who, () -> new Basket(List.of()), basket -> {
            List<Line> more = new ArrayList<>(basket.items());
            more.add(new Line(what, 1));
            return new Basket(more);
        });
    }

    @Cached("10m")
    public Offer offer(int id) {
        loaded.incrementAndGet();
        return new Offer(id, List.of(new Line("tea", 2)));
    }
}
