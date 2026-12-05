import gvm.runtime.GvmRuntime;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.TreeMap;

/**
 * Real-JVM interop & benchmark application loading zero-GC RBTree.class (compiled from RBTree.jless)
 * alongside standard GC Java (GcRBTree.java & java.util.TreeMap) on HotSpot OpenJDK 25.
 */
public class Main {
    private static final com.sun.management.ThreadMXBean THREAD_MX =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long totalGcCount() {
        long count = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = bean.getCollectionCount();
            if (c > 0) count += c;
        }
        return count;
    }

    private static long totalGcTimeMs() {
        long ms = 0;
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            long t = bean.getCollectionTime();
            if (t > 0) ms += t;
        }
        return ms;
    }

    private static long treeMapBenchmark(long n, long lookups) {
        TreeMap<Long, Long> map = new TreeMap<>();
        for (long i = 0; i < n; i++) {
            long k = (i * 2654435761L) % 1000000007L;
            map.put(k, k * 3L + 7L);
        }
        long checksum = 0;
        for (long j = 0; j < lookups; j++) {
            long q = (j * 2654435761L) % 1000000007L;
            Long v = map.get(q);
            if (v != null) {
                checksum += v;
            }
        }
        return checksum;
    }

    @FunctionalInterface
    interface Workload {
        long run();
    }

    record BenchResult(
            String label,
            double totalMs,
            double avgMs,
            double p99Ms,
            long heapAllocBytes,
            long gcCount,
            long gcTimeMs,
            long checksum
    ) {}

    private static BenchResult runBench(String label, int warmup, int iters, Workload w) {
        long sink = 0;
        for (int i = 0; i < warmup; i++) {
            sink ^= w.run();
        }
        System.gc();

        double[] times = new double[iters];
        long gcBefore = totalGcCount();
        long gcMsBefore = totalGcTimeMs();
        long allocBefore = THREAD_MX.getCurrentThreadAllocatedBytes();
        long t0All = System.nanoTime();

        long lastChecksum = 0;
        for (int i = 0; i < iters; i++) {
            long t0 = System.nanoTime();
            lastChecksum = w.run();
            long t1 = System.nanoTime();
            times[i] = (t1 - t0) / 1_000_000.0;
            sink ^= lastChecksum;
        }

        long t1All = System.nanoTime();
        long allocAfter = THREAD_MX.getCurrentThreadAllocatedBytes();
        long gcAfter = totalGcCount();
        long gcMsAfter = totalGcTimeMs();

        if (sink == 0xDEAD_BEEF_CAFE_BABEL) {
            System.out.println("unreachable: " + sink);
        }

        Arrays.sort(times);
        double totalMs = (t1All - t0All) / 1_000_000.0;
        double avgMs = totalMs / iters;
        double p99Ms = times[Math.min(iters - 1, (int) Math.ceil(iters * 0.99) - 1)];
        return new BenchResult(
                label,
                totalMs,
                avgMs,
                p99Ms,
                Math.max(0L, allocAfter - allocBefore),
                gcAfter - gcBefore,
                gcMsAfter - gcMsBefore,
                lastChecksum
        );
    }

    private static void printTableHeader(long n, long lookups, int iters) {
        System.out.printf("%n=== Workload: N = %,d nodes | %,d lookups | %d iterations ===%n", n, lookups, iters);
        System.out.printf("%-26s | %9s | %9s | %9s | %13s | %6s | %8s%n",
                "Implementation", "Total ms", "Avg ms", "P99 ms", "JVM Heap Alloc", "GCs", "GC ms");
        System.out.println("-".repeat(97));
    }

    private static void printRow(BenchResult r) {
        String allocStr = r.heapAllocBytes == 0
                ? "0 B"
                : String.format("%.2f MB", r.heapAllocBytes / (1024.0 * 1024.0));
        System.out.printf("%-26s | %9.2f | %9.3f | %9.3f | %13s | %6d | %8d%n",
                r.label, r.totalMs, r.avgMs, r.p99Ms, allocStr, r.gcCount, r.gcTimeMs);
    }

    public static void main(String[] args) {
        System.out.println("JVM: " + System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));

        // 1. Interop & Correctness Verification: regular Java calling .jless compiled class
        boolean jlessValid = RBTree.verifyTree(2_000);
        boolean gcValid = GcRBTree.verifyTree(2_000);
        long[] filtered = RBTree.filterPositive(new long[]{-5, 10, -2, 25, 7, 0, -9, 42});

        long jlessCheck = RBTree.benchmarkInsertAndLookup(2_000, 2_500);
        long gcCheck = GcRBTree.benchmarkInsertAndLookup(2_000, 2_500);
        long tmCheck = treeMapBenchmark(2_000, 2_500);

        System.out.println("\n--- Interop & Correctness Checks ---");
        System.out.println("RBTree.jless verifyTree(2,000)   : " + jlessValid);
        System.out.println("GcRBTree     verifyTree(2,000)   : " + gcValid);
        System.out.println("RBTree.jless filterPositive(...) : " + Arrays.toString(filtered));
        System.out.println("Checksum match (jless == gc == TreeMap): "
                + (jlessCheck == gcCheck && gcCheck == tmCheck) + " (" + jlessCheck + ")");

        if (!jlessValid || !gcValid || jlessCheck != gcCheck || gcCheck != tmCheck) {
            throw new AssertionError("Verification failed!");
        }

        // 2. Benchmarks across 3 scales (build N-node RB-tree + N lookups + teardown per iter)
        long[][] suites = {
                // { N, lookups, warmupIters, measuredIters }
                {10_000, 10_000, 15, 50},
                {50_000, 50_000, 8, 25},
                {200_000, 200_000, 4, 10},
        };

        GvmRuntime rt = GvmRuntime.current();

        for (long[] suite : suites) {
            long n = suite[0];
            long lookups = suite[1];
            int warmup = (int) suite[2];
            int iters = (int) suite[3];

            printTableHeader(n, lookups, iters);

            rt.resetStats();
            BenchResult jlessRes = runBench("RBTree.jless (Zero-GC)", warmup, iters,
                    () -> RBTree.benchmarkInsertAndLookup(n, lookups));
            long jlessPeakBytes = rt.totalPeakBytes();
            long jlessFinalBytes = rt.totalFinalBytes();
            long jlessResets = rt.resets;

            BenchResult gcRes = runBench("GcRBTree.java (GC Heap)", warmup, iters,
                    () -> GcRBTree.benchmarkInsertAndLookup(n, lookups));

            BenchResult tmRes = runBench("java.util.TreeMap (GC)", warmup, iters,
                    () -> treeMapBenchmark(n, lookups));

            if (jlessRes.checksum != gcRes.checksum || gcRes.checksum != tmRes.checksum) {
                throw new AssertionError("Benchmark checksum mismatch!");
            }

            printRow(jlessRes);
            printRow(gcRes);
            printRow(tmRes);
            System.out.printf(
                    "  [GVM Off-Heap Telemetry] peak=%.2f MB (S0=%.2f MB), final=%d B, O(1) RESETs=%,d%n",
                    jlessPeakBytes / (1024.0 * 1024.0),
                    rt.peak[0] / (1024.0 * 1024.0),
                    jlessFinalBytes,
                    jlessResets
            );
        }
    }
}
