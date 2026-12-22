package io.github.b077as.summer.scheduler;

import java.util.function.BooleanSupplier;

/** The run that the current thread is doing. */
public final class Run {
    static final ScopedValue<BooleanSupplier> CURRENT = ScopedValue.newInstance();

    private Run() { }

    /**
     * False once another instance may have taken this job over, which happens if this one was cut off from the store for
     * longer than the lease. A long job can ask before it writes.
     */
    public static boolean stillMine() {
        if (!CURRENT.isBound()) throw new IllegalStateException("not inside a job");
        return CURRENT.get().getAsBoolean();
    }
}
