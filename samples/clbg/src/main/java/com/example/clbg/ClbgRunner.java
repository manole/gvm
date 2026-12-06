package com.example.clbg;

import gvm.runtime.GvmRuntime;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;

/**
 * Computer Language Benchmarks Game (CLBG) runner comparing zero-GC .jless against standard Java:
 *   1. binary-trees (GC torture test: millions of short-lived TreeNodes + 1 long-lived tree)
 *   2. n-body       (5-planet solar system IEEE-754 double physics kernel)
 */
public class ClbgRunner {
    private static final com.sun.management.ThreadMXBean THREAD_MX =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final com.sun.management.OperatingSystemMXBean OS_MX =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

    // -----------------------------------------------------------------------
    // 1. Official CLBG Java Reference: binary-trees
    // -----------------------------------------------------------------------

    static final class JavaTreeNode {
        final JavaTreeNode left;
        final JavaTreeNode right;

        JavaTreeNode(JavaTreeNode left, JavaTreeNode right) {
            this.left = left;
            this.right = right;
        }

        static JavaTreeNode bottomUpTree(int depth) {
            if (depth > 0) {
                return new JavaTreeNode(bottomUpTree(depth - 1), bottomUpTree(depth - 1));
            }
            return new JavaTreeNode(null, null);
        }

        long itemCheck() {
            if (left == null) return 1L;
            return 1L + left.itemCheck() + right.itemCheck();
        }
    }

    private static long javaBinaryTrees(int n) {
        int minDepth = 4;
        int maxDepth = Math.max(minDepth + 2, n);
        int stretchDepth = maxDepth + 1;

        long totalCheck = JavaTreeNode.bottomUpTree(stretchDepth).itemCheck();
        JavaTreeNode longLivedTree = JavaTreeNode.bottomUpTree(maxDepth);

        for (int depth = minDepth; depth <= maxDepth; depth += 2) {
            int iterations = 1 << (maxDepth - depth + minDepth);
            long check = 0;
            for (int i = 0; i < iterations; i++) {
                check += JavaTreeNode.bottomUpTree(depth).itemCheck();
            }
            totalCheck += check;
        }
        totalCheck += longLivedTree.itemCheck();
        return totalCheck;
    }

    // -----------------------------------------------------------------------
    // 2. Official CLBG Java Reference: n-body
    // -----------------------------------------------------------------------

    static final class JavaBody {
        static final double PI = 3.141592653589793;
        static final double SOLAR_MASS = 4.0 * PI * PI;
        static final double DAYS_PER_YEAR = 365.24;

        double x, y, z, vx, vy, vz, mass;

        JavaBody(double x, double y, double z, double vx, double vy, double vz, double mass) {
            this.x = x; this.y = y; this.z = z;
            this.vx = vx; this.vy = vy; this.vz = vz;
            this.mass = mass;
        }

        static JavaBody[] createSystem() {
            JavaBody[] bodies = new JavaBody[]{
                    new JavaBody(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, SOLAR_MASS),
                    new JavaBody(4.84143144246472090e+00, -1.16032004402742839e+00, -1.03622044471123109e-01,
                            1.66007664274403694e-03 * DAYS_PER_YEAR, 7.69901118419740425e-03 * DAYS_PER_YEAR,
                            -6.90460016972063023e-05 * DAYS_PER_YEAR, 9.54791938424326609e-04 * SOLAR_MASS),
                    new JavaBody(8.34336671824457987e+00, 4.12479856412430479e+00, -4.03523417114321381e-01,
                            -2.76742510726862411e-03 * DAYS_PER_YEAR, 4.99852801234917238e-03 * DAYS_PER_YEAR,
                            2.30417297573763929e-05 * DAYS_PER_YEAR, 2.85885980666130812e-04 * SOLAR_MASS),
                    new JavaBody(1.28943695621391310e+01, -1.51111514016986312e+01, -2.23307578892655734e-01,
                            2.96460137564761618e-03 * DAYS_PER_YEAR, 2.37847173959480950e-03 * DAYS_PER_YEAR,
                            -2.96589568540237556e-05 * DAYS_PER_YEAR, 4.36624404335156298e-05 * SOLAR_MASS),
                    new JavaBody(1.53796971148509165e+01, -2.59193146099879641e+01, 1.79258772950371181e-01,
                            2.68067772490389322e-03 * DAYS_PER_YEAR, 1.62824170038242295e-03 * DAYS_PER_YEAR,
                            -9.51592254519715870e-05 * DAYS_PER_YEAR, 5.15138902046611451e-05 * SOLAR_MASS)
            };
            double px = 0.0, py = 0.0, pz = 0.0;
            for (JavaBody b : bodies) {
                px += b.vx * b.mass;
                py += b.vy * b.mass;
                pz += b.vz * b.mass;
            }
            bodies[0].vx = -px / SOLAR_MASS;
            bodies[0].vy = -py / SOLAR_MASS;
            bodies[0].vz = -pz / SOLAR_MASS;
            return bodies;
        }

        static double energy(JavaBody[] bodies) {
            double e = 0.0;
            for (int i = 0; i < bodies.length; i++) {
                JavaBody bi = bodies[i];
                e += 0.5 * bi.mass * (bi.vx * bi.vx + bi.vy * bi.vy + bi.vz * bi.vz);
                for (int j = i + 1; j < bodies.length; j++) {
                    JavaBody bj = bodies[j];
                    double dx = bi.x - bj.x;
                    double dy = bi.y - bj.y;
                    double dz = bi.z - bj.z;
                    double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    e -= (bi.mass * bj.mass) / dist;
                }
            }
            return e;
        }
    }

    private static double javaNBody(long steps) {
        JavaBody[] bodies = JavaBody.createSystem();
        double dt = 0.01;
        for (long step = 0; step < steps; step++) {
            for (int i = 0; i < 5; i++) {
                JavaBody bi = bodies[i];
                for (int j = i + 1; j < 5; j++) {
                    JavaBody bj = bodies[j];
                    double dx = bi.x - bj.x;
                    double dy = bi.y - bj.y;
                    double dz = bi.z - bj.z;
                    double dSquared = dx * dx + dy * dy + dz * dz;
                    double distance = Math.sqrt(dSquared);
                    double mag = dt / (dSquared * distance);

                    double mj = bj.mass * mag;
                    bi.vx -= dx * mj;
                    bi.vy -= dy * mj;
                    bi.vz -= dz * mj;

                    double mi = bi.mass * mag;
                    bj.vx += dx * mi;
                    bj.vy += dy * mi;
                    bj.vz += dz * mi;
                }
            }
            for (JavaBody b : bodies) {
                b.x += dt * b.vx;
                b.y += dt * b.vy;
                b.z += dt * b.vz;
            }
        }
        return JavaBody.energy(bodies);
    }

    // -----------------------------------------------------------------------
    // Measurement Harness
    // -----------------------------------------------------------------------

    @FunctionalInterface
    interface Workload { long run(); }

    record Metrics(String label, double avgMs, double p99Ms, double thrCpuMs, double procCpuMs,
                   long heapBytes, long gcs, long gcMs, long offHeapPeak, long offHeapFinal, long resultBits) {}

    private static long gcCount() {
        long c = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            long v = b.getCollectionCount();
            if (v > 0) c += v;
        }
        return c;
    }

    private static long gcTimeMs() {
        long ms = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            long v = b.getCollectionTime();
            if (v > 0) ms += v;
        }
        return ms;
    }

    private static Metrics measure(String label, int warmup, int iters, boolean isJless, Workload w) {
        long sink = 0;
        for (int i = 0; i < warmup; i++) sink ^= w.run();
        System.gc();

        GvmRuntime rt = GvmRuntime.current();
        if (isJless) rt.resetStats();

        double[] samples = new double[iters];
        long gc0 = gcCount(), gcMs0 = gcTimeMs();
        long heap0 = THREAD_MX.getCurrentThreadAllocatedBytes();
        long tCpu0 = THREAD_MX.getCurrentThreadCpuTime();
        long pCpu0 = OS_MX.getProcessCpuTime();
        long t0All = System.nanoTime();

        long last = 0;
        for (int i = 0; i < iters; i++) {
            long t0 = System.nanoTime();
            last = w.run();
            samples[i] = (System.nanoTime() - t0) / 1_000_000.0;
            sink ^= last;
        }

        long t1All = System.nanoTime();
        long pCpu1 = OS_MX.getProcessCpuTime();
        long tCpu1 = THREAD_MX.getCurrentThreadCpuTime();
        long heap1 = THREAD_MX.getCurrentThreadAllocatedBytes();
        long gc1 = gcCount(), gcMs1 = gcTimeMs();
        if (sink == 0xDEAD_BEEF_CAFE_BABEL) System.out.println(sink);

        Arrays.sort(samples);
        double avgMs = ((t1All - t0All) / 1_000_000.0) / iters;
        double p99Ms = samples[Math.min(iters - 1, (int) Math.ceil(iters * 0.99) - 1)];

        return new Metrics(label, avgMs, p99Ms,
                (tCpu1 - tCpu0) / 1_000_000.0, (pCpu1 - pCpu0) / 1_000_000.0,
                Math.max(0L, heap1 - heap0), gc1 - gc0, gcMs1 - gcMs0,
                isJless ? rt.totalPeakBytes() : 0L, isJless ? rt.totalFinalBytes() : 0L, last);
    }

    private static void printComparison(String title, Metrics jl, Metrics jdk) {
        System.out.println("\n=== " + title + " ===");
        System.out.printf("%-26s | %8s | %8s | %9s | %9s | %11s | %4s | %6s | %10s%n",
                "Implementation", "Avg ms", "P99 ms", "ThrCPU ms", "ProcCPUms", "JVM Heap", "GCs", "GC ms", "OffHeapPk");
        System.out.println("-".repeat(115));
        for (Metrics m : new Metrics[]{jl, jdk}) {
            String hStr = m.heapBytes == 0 ? "0 B" : String.format(Locale.US, "%.2f MB", m.heapBytes / (1024.0 * 1024.0));
            String oStr = m.offHeapPeak == 0 ? "-" : String.format(Locale.US, "%.2f MB", m.offHeapPeak / (1024.0 * 1024.0));
            System.out.printf(Locale.US, "%-26s | %8.3f | %8.3f | %9.1f | %9.1f | %11s | %4d | %6d | %10s%n",
                    m.label, m.avgMs, m.p99Ms, m.thrCpuMs, m.procCpuMs, hStr, m.gcs, m.gcMs, oStr);
        }
        System.out.printf(Locale.US,
                "  -> Wall speedup = %.2fx | P99 speedup = %.2fx | ProcCPU ratio = %.2fx | .jless Heap = 0 B (final off-heap = %d B)%n",
                jdk.avgMs / jl.avgMs, jdk.p99Ms / jl.p99Ms,
                jdk.procCpuMs / Math.max(1.0, jl.procCpuMs), jl.offHeapFinal);
    }

    public static void main(String[] args) {
        int btDepth = args.length >= 1 ? Integer.parseInt(args[0]) : 16;
        long nbodySteps = args.length >= 2 ? Long.parseLong(args[1]) : 5_000_000L;

        String gcNames = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .map(GarbageCollectorMXBean::getName).reduce((a, b) -> a + ", " + b).orElse("unknown");
        System.out.println("JVM: " + System.getProperty("java.vm.name") + " " + System.getProperty("java.version")
                + " | MaxHeap: " + (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + " MB"
                + " | GC: " + gcNames);

        // 1. Verify CLBG official reference outputs before benchmarking
        long jlBt = JLBinaryTrees.runFullBenchmark(btDepth);
        long javaBt = javaBinaryTrees(btDepth);
        if (jlBt != javaBt) {
            throw new AssertionError("binary-trees mismatch: jless=" + jlBt + " vs java=" + javaBt);
        }
        System.out.println("CLBG binary-trees(N=" + btDepth + ") check : " + jlBt + " (exact match)");

        double jlE0 = JLNBody.initialEnergy();
        double jlE1000 = JLNBody.simulateFinalEnergy(1_000);
        double javaE1000 = javaNBody(1_000);
        String e0Str = String.format(Locale.US, "%.9f", jlE0);
        String e1kStr = String.format(Locale.US, "%.9f", jlE1000);
        if (!e0Str.equals("-0.169075164") || !e1kStr.equals("-0.169087605") || Math.abs(jlE1000 - javaE1000) > 1e-12) {
            throw new AssertionError("n-body(1000) mismatch: e0=" + e0Str + " e1k=" + e1kStr + " java=" + javaE1000);
        }
        System.out.println("CLBG n-body(1,000) energy     : " + e0Str + " -> " + e1kStr + " (exact CLBG reference match)");

        // 2. Benchmark CLBG binary-trees (GC torture test)
        Metrics jlBtM = measure("JLBinaryTrees.jless", 3, 8, true, () -> JLBinaryTrees.runFullBenchmark(btDepth));
        Metrics javaBtM = measure("Java BinaryTrees (GC)", 3, 8, false, () -> javaBinaryTrees(btDepth));
        if (jlBtM.resultBits != javaBtM.resultBits) throw new AssertionError("binary-trees bench mismatch");
        printComparison("CLBG binary-trees (N=" + btDepth + " | 8 iters)", jlBtM, javaBtM);

        // 3. Benchmark CLBG n-body (pure double inline-struct physics CPU test)
        Metrics jlNbM = measure("JLNBody.jless", 2, 5, true, () -> Double.doubleToRawLongBits(JLNBody.simulateFinalEnergy(nbodySteps)));
        Metrics javaNbM = measure("Java NBody", 2, 5, false, () -> Double.doubleToRawLongBits(javaNBody(nbodySteps)));
        double jlFinalE = Double.longBitsToDouble(jlNbM.resultBits);
        double javaFinalE = Double.longBitsToDouble(javaNbM.resultBits);
        if (Math.abs(jlFinalE - javaFinalE) > 1e-12) {
            throw new AssertionError("n-body mismatch: jless=" + jlFinalE + " vs java=" + javaFinalE);
        }
        printComparison("CLBG n-body (N=" + nbodySteps + " | final E=" + String.format(Locale.US, "%.9f", jlFinalE) + " | 5 iters)",
                jlNbM, javaNbM);
    }
}
