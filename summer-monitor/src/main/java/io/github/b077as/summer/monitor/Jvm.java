package io.github.b077as.summer.monitor;

import io.github.b077as.summer.core.Metrics;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;

/** The virtual machine's own numbers. Loading what knows them takes a while, so it is done when somebody first asks. */
final class Jvm {
    private Jvm() { }

    static void measure(Metrics m) {
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        m.gauge("jvm_memory_used_bytes", () -> memory.getHeapMemoryUsage().getUsed(), "area", "heap");
        m.gauge("jvm_memory_used_bytes", () -> memory.getNonHeapMemoryUsage().getUsed(), "area", "nonheap");
        m.gauge("jvm_memory_max_bytes", () -> memory.getHeapMemoryUsage().getMax(), "area", "heap");
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            m.counter("jvm_gc_collections", gc::getCollectionCount, "gc", gc.getName());
            m.counter("jvm_gc_seconds", () -> gc.getCollectionTime() / 1e3, "gc", gc.getName());
        }
        var threads = ManagementFactory.getThreadMXBean();
        m.describe("jvm_threads", "platform threads; virtual ones are not counted by the JVM");
        m.gauge("jvm_threads", threads::getThreadCount);
        var runtime = ManagementFactory.getRuntimeMXBean();
        m.gauge("process_uptime_seconds", () -> runtime.getUptime() / 1e3);
        m.gauge("process_start_time_seconds", () -> runtime.getStartTime() / 1e3);
        OperatingSystemMXBean system = ManagementFactory.getOperatingSystemMXBean();
        m.gauge("system_cpus", system::getAvailableProcessors);
        if (system instanceof com.sun.management.OperatingSystemMXBean more) m.counter("process_cpu_seconds", () -> more.getProcessCpuTime() / 1e9);
    }
}
