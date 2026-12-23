package check;

import io.github.b077as.summer.scheduler.Job;
import io.github.b077as.summer.scheduler.OneShot;

/** Its data is stored as JSON: a record the scheduler reads back by reflection. */
@Job("once")
public class Once extends OneShot<Once.Order> {
    public record Order(String what) { }

    private final Work work;

    public Once(Work work) { this.work = work; }

    @Override public void run(Order order) { work.once.add(order.what()); }
}
