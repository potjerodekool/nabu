package io.github.potjerodekool.nabu.util;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Where the time and the memory of a build go. The compiler and the backend call {@link #step} where a step begins,
 * which ends the step before it; {@code nabu-native-image --timings} starts the measurement and reports it. Without
 * {@link #start} the calls do nothing.
 */
public final class BuildTimings {

    /**
     * @param cpuMillis the processor time of this process during the step, or -1 when this JVM cannot tell
     * @param peakBytes the most memory that this process was seen to hold during the step (not of the programs it
     *                  starts, such as the linker), or -1
     */
    public record Step(String name, long wallMillis, long cpuMillis, long peakBytes) {
    }

    private static final long SAMPLE_MILLIS = 500;

    private static List<Step> steps;
    private static String current;
    private static long wallStart;
    private static long cpuStart;
    private static long peak;
    private static Thread sampler;

    private BuildTimings() {
    }

    /** Starts a measurement with a first step. */
    public static synchronized void start(final String name) {
        steps = new ArrayList<>();
        begin(name);
        sampler = new Thread(BuildTimings::sample, "build-timings");
        sampler.setDaemon(true);
        sampler.start();
    }

    public static synchronized void step(final String name) {
        if (steps != null) {
            end();
            begin(name);
        }
    }

    /** Ends the measurement; empty when none was started. */
    public static synchronized List<Step> stop() {
        if (steps == null) {
            return List.of();
        }
        end();
        final List<Step> result = List.copyOf(steps);
        steps = null;
        sampler.interrupt();
        sampler = null;
        return result;
    }

    private static void begin(final String name) {
        current = name;
        wallStart = System.nanoTime();
        cpuStart = processCpuNanos();
        peak = memoryBytes();
    }

    private static void end() {
        peak = Math.max(peak, memoryBytes());
        final long cpu = processCpuNanos();
        steps.add(new Step(current, (System.nanoTime() - wallStart) / 1_000_000,
                cpu < 0 || cpuStart < 0 ? -1 : (cpu - cpuStart) / 1_000_000, peak));
    }

    private static void sample() {
        final Thread self = Thread.currentThread();
        while (!self.isInterrupted()) {
            final long bytes = memoryBytes();
            synchronized (BuildTimings.class) {
                if (sampler != self) {
                    return;
                }
                peak = Math.max(peak, bytes);
            }
            try {
                Thread.sleep(SAMPLE_MILLIS);
            } catch (final InterruptedException e) {
                return;
            }
        }
    }

    private static long processCpuNanos() {
        try {
            if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
                return os.getProcessCpuTime();
            }
        } catch (final LinkageError e) {
            // a Java runtime without jdk.management
        }
        return -1;
    }

    /** The memory this process holds: the heap and what LLVM allocates outside it. */
    private static long memoryBytes() {
        final String system = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (system.startsWith("linux")) {
                return residentBytes(Files.readAllLines(Path.of("/proc/self/status")));
            }
            if (system.startsWith("mac")) {
                final Process ps = new ProcessBuilder("ps", "-o", "rss=", "-p",
                        Long.toString(ProcessHandle.current().pid())).start();
                return Long.parseLong(new String(ps.getInputStream().readAllBytes()).trim()) * 1024;
            }
            // Windows: the committed private memory
            if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
                return os.getCommittedVirtualMemorySize();
            }
        } catch (final IOException | NumberFormatException | LinkageError e) {
            // not known on this system
        }
        return -1;
    }

    /** The {@code VmRSS} line of {@code /proc/self/status}, in bytes, or -1. */
    static long residentBytes(final List<String> status) {
        for (final String line : status) {
            if (line.startsWith("VmRSS:")) {
                return Long.parseLong(line.replaceAll("\\D", "")) * 1024;
            }
        }
        return -1;
    }

    /** The steps as a table for a person. */
    public static String table(final List<Step> steps) {
        final StringBuilder text = new StringBuilder(String.format(Locale.ROOT, "%-40s %9s %9s %12s%n",
                "step", "wall s", "cpu s", "peak memory"));
        long wall = 0;
        long cpu = 0;
        long max = -1;
        for (final Step step : steps) {
            text.append(row(step.name(), step.wallMillis(), step.cpuMillis(), step.peakBytes()));
            wall += step.wallMillis();
            cpu = cpu < 0 || step.cpuMillis() < 0 ? -1 : cpu + step.cpuMillis();
            max = Math.max(max, step.peakBytes());
        }
        return text.append(row("total", wall, cpu, max)).toString();
    }

    private static String row(final String name, final long wall, final long cpu, final long peak) {
        return String.format(Locale.ROOT, "%-40s %9.1f %9s %12s%n", name, wall / 1000.0,
                cpu < 0 ? "?" : String.format(Locale.ROOT, "%.1f", cpu / 1000.0),
                peak < 0 ? "?" : String.format(Locale.ROOT, "%.1f GB", peak / (double) (1L << 30)));
    }

    /** The steps for a program: {@code {"steps": [{"name", "wallMillis", "cpuMillis", "peakBytes"}]}}. */
    public static String json(final List<Step> steps) {
        final StringBuilder text = new StringBuilder("{\n  \"steps\": [");
        String separator = "\n";
        for (final Step step : steps) {
            text.append(separator).append("    {\"name\": \"")
                    .append(step.name().replace("\\", "\\\\").replace("\"", "\\\""))
                    .append("\", \"wallMillis\": ").append(step.wallMillis())
                    .append(", \"cpuMillis\": ").append(step.cpuMillis())
                    .append(", \"peakBytes\": ").append(step.peakBytes()).append('}');
            separator = ",\n";
        }
        return text.append("\n  ]\n}\n").toString();
    }
}
