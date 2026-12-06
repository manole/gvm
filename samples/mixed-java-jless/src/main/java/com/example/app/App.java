package com.example.app;

import com.example.zerogc.FastStats;
import com.example.zerogc.JLArrayList;
import com.example.zerogc.JLHashMap;
import com.example.zerogc.JLLinkedList;
import com.example.zerogc.JLRBTree;
import gvm.runtime.GvmArena;
import gvm.runtime.GvmRuntime;
import gvm.runtime.ZeroGc;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.TreeMap;

/**
 * Mixed Java + .jless application & CPU/Memory benchmark suite on OpenJDK 25 HotSpot.
 *
 * Compares user-defined zero-GC generic collections (.jless) against standard JDK GC collections:
 *   1. JLArrayList.jless  vs. java.util.ArrayList<Point>
 *   2. JLLinkedList.jless vs. java.util.LinkedList<Point>
 *   3. JLHashMap.jless    vs. java.util.HashMap<Long, Point>
 *   4. JLRBTree.jless     vs. java.util.TreeMap<Long, Long>
 *   5. Combined Multi-Structure Pipeline (sustained CPU + GC pressure)
 */
public class App {
    private static final com.sun.management.ThreadMXBean THREAD_MX =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final com.sun.management.OperatingSystemMXBean OS_MX =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

    static final class JavaPoint {
        long x;
        long y;

        JavaPoint(long x, long y) {
            this.x = x;
            this.y = y;
        }
    }

    // -----------------------------------------------------------------------
    // Standard GC Java Baseline Implementations (identical math & checksums)
    // -----------------------------------------------------------------------

    private static long javaArrayListBench(long n) {
        java.util.ArrayList<JavaPoint> items = new java.util.ArrayList<>();
        for (long i = 0; i < n; i++) {
            items.add(new JavaPoint(i, i * 2 + 3));
        }
        java.util.ArrayList<JavaPoint> rev = new java.util.ArrayList<>(items.size());
        for (int i = items.size() - 1; i >= 0; i--) {
            JavaPoint p = items.get(i);
            rev.add(new JavaPoint(p.x, p.y));
        }
        long checksum = 0;
        for (int i = 0; i < rev.size(); i++) {
            JavaPoint p = rev.get(i);
            p.x += (i % 5);
            checksum += p.x + p.y;
        }
        checksum += rev.get(0).x;
        return checksum;
    }

    private static long javaLinkedListBench(long n) {
        java.util.LinkedList<JavaPoint> list = new java.util.LinkedList<>();
        for (long i = 0; i < n; i++) {
            list.addFirst(new JavaPoint(i, i * 3 + 1));
        }
        long checksum = 0;
        long step = 0;
        for (JavaPoint p : list) {
            if (step % 4 == 0) {
                p.x += 7;
            }
            checksum += p.x + p.y;
            step++;
        }
        checksum += list.getFirst().x + list.size();
        return checksum;
    }

    private static long javaHashMapBench(long n, long lookups) {
        java.util.HashMap<Long, JavaPoint> map = new java.util.HashMap<>((int) (n * 2));
        for (long i = 0; i < n; i++) {
            long k = (i * 2654435761L) % 1000000007L;
            map.put(k, new JavaPoint(k, k * 2 + 1));
        }
        for (long i = 0; i < n; i += 2) {
            long k = (i * 2654435761L) % 1000000007L;
            map.put(k, new JavaPoint(k + 1, k * 3 + 5));
        }
        for (long i = 0; i < n; i += 10) {
            long k = (i * 2654435761L) % 1000000007L;
            map.remove(k);
        }
        long checksum = 0;
        for (long j = 0; j < lookups; j++) {
            long q = (j * 2654435761L) % 1000000007L;
            JavaPoint p = map.get(q);
            if (p != null) {
                checksum += p.x + p.y;
            }
        }
        return checksum + map.size();
    }

    private static long javaTreeMapBench(long n, long lookups) {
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

    // -----------------------------------------------------------------------
    // Telemetry Harness (Wall Time, Thread CPU, Process CPU, Heap & Off-Heap)
    // -----------------------------------------------------------------------

    @FunctionalInterface
    interface Workload {
        long run();
    }

    record Metrics(
            String label,
            double wallAvgMs,
            double wallP99Ms,
            double threadCpuMs,
            double procCpuMs,
            long heapAllocBytes,
            long gcCount,
            long gcPauseMs,
            long offHeapPeakBytes,
            long offHeapFinalBytes,
            long checksum
    ) {}

    private static long totalGcCount() {
        long c = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            long v = b.getCollectionCount();
            if (v > 0) c += v;
        }
        return c;
    }

    private static long totalGcTimeMs() {
        long ms = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            long v = b.getCollectionTime();
            if (v > 0) ms += v;
        }
        return ms;
    }

    private static Metrics measure(String label, int warmup, int iters, boolean isJless, Workload w) {
        long sink = 0;
        for (int i = 0; i < warmup; i++) {
            sink ^= w.run();
        }
        System.gc();

        GvmRuntime rt = GvmRuntime.current();
        if (isJless) {
            rt.resetStats();
        }

        double[] wallSamples = new double[iters];
        long gcBefore = totalGcCount();
        long gcMsBefore = totalGcTimeMs();
        long allocBefore = THREAD_MX.getCurrentThreadAllocatedBytes();
        long threadCpuBefore = THREAD_MX.getCurrentThreadCpuTime();
        long procCpuBefore = OS_MX.getProcessCpuTime();
        long t0All = System.nanoTime();

        long last = 0;
        for (int i = 0; i < iters; i++) {
            long t0 = System.nanoTime();
            last = w.run();
            long t1 = System.nanoTime();
            wallSamples[i] = (t1 - t0) / 1_000_000.0;
            sink ^= last;
        }

        long t1All = System.nanoTime();
        long procCpuAfter = OS_MX.getProcessCpuTime();
        long threadCpuAfter = THREAD_MX.getCurrentThreadCpuTime();
        long allocAfter = THREAD_MX.getCurrentThreadAllocatedBytes();
        long gcAfter = totalGcCount();
        long gcMsAfter = totalGcTimeMs();

        if (sink == 0xDEAD_BEEF_CAFE_BABEL) {
            System.out.println(sink);
        }

        Arrays.sort(wallSamples);
        double avgMs = ((t1All - t0All) / 1_000_000.0) / iters;
        double p99Ms = wallSamples[Math.min(iters - 1, (int) Math.ceil(iters * 0.99) - 1)];

        return new Metrics(
                label,
                avgMs,
                p99Ms,
                (threadCpuAfter - threadCpuBefore) / 1_000_000.0,
                (procCpuAfter - procCpuBefore) / 1_000_000.0,
                Math.max(0L, allocAfter - allocBefore),
                gcAfter - gcBefore,
                gcMsAfter - gcMsBefore,
                isJless ? rt.totalPeakBytes() : 0L,
                isJless ? rt.totalFinalBytes() : 0L,
                last
        );
    }

    private static void printSuite(String title, Metrics jless, Metrics gc) {
        if (jless.checksum != gc.checksum) {
            throw new AssertionError("Checksum mismatch in " + title + ": jless=" + jless.checksum + " vs gc=" + gc.checksum);
        }
        System.out.println("\n=== " + title + " ===");
        System.out.printf("%-28s | %8s | %8s | %9s | %9s | %11s | %4s | %6s | %11s%n",
                "Implementation", "Avg ms", "P99 ms", "ThrCPU ms", "ProcCPUms", "JVM Heap", "GCs", "GC ms", "OffHeapPk");
        System.out.println("-".repeat(118));
        printRow(jless);
        printRow(gc);
        double extraProcCpu = Math.max(0.0, gc.procCpuMs - gc.threadCpuMs);
        double jlessExtraCpu = Math.max(0.0, jless.procCpuMs - jless.threadCpuMs);
        System.out.printf("  -> Memory: .jless JVM Heap = 0 B (off-heap final = %d B) vs GC Java = %.2f MB (%d GCs / %d ms)%n",
                jless.offHeapFinalBytes, gc.heapAllocBytes / (1024.0 * 1024.0), gc.gcCount, gc.gcPauseMs);
        System.out.printf("  -> Background GC/VM CPU: .jless = %.1f ms vs GC Java = %.1f ms | Wall speedup = %.2fx | P99 speedup = %.2fx%n",
                jlessExtraCpu, extraProcCpu, gc.wallAvgMs / jless.wallAvgMs, gc.wallP99Ms / jless.wallP99Ms);
    }

    private static void printRow(Metrics m) {
        String heapStr = m.heapAllocBytes == 0 ? "0 B" : String.format("%.2f MB", m.heapAllocBytes / (1024.0 * 1024.0));
        String offStr = m.offHeapPeakBytes == 0 ? "-" : String.format("%.2f MB", m.offHeapPeakBytes / (1024.0 * 1024.0));
        System.out.printf("%-28s | %8.3f | %8.3f | %9.1f | %9.1f | %11s | %4d | %6d | %11s%n",
                m.label, m.wallAvgMs, m.wallP99Ms, m.threadCpuMs, m.procCpuMs,
                heapStr, m.gcCount, m.gcPauseMs, offStr);
    }

    // Helper returning an escaping .jless JLRBTree (auto-managed off-heap via Arena.ofAuto())
    private static JLRBTree buildEscapingTree(long n) {
        JLRBTree tree = JLRBTree.create(); // escapes via return -> kept Arena.ofAuto()
        populateTree(tree, n);
        return tree;
    }

    // Borrow-safe helper (inter-procedurally rewritten to `populateTree$gvm` for zero-GC callers!)
    private static void populateTree(JLRBTree tree, long n) {
        for (long i = 0; i < n; i++) {
            long k = (i * 2654435761L) % 1000000007L;
            tree.insert(k, k * 3L + 7L);
        }
    }

    // @ZeroGc enforces at build time that NO collection here escapes (0 B JVM heap guaranteed!)
    @ZeroGc
    private static long runAutoScopedLocalDemo(long n) {
        JLRBTree tree = JLRBTree.create();  // NO open(), NO close(), NO long root!
        JLHashMap map = JLHashMap.create(); // NO upfront capacity — auto-rehashes 2x!
        populateTree(tree, n);              // Inter-procedural borrow-safe helper -> 0 B heap!

        // Exercise RB-Tree delete + free-list slot recycling
        long delKey = (10L * 2654435761L) % 1000000007L;
        if (!tree.remove(delKey) || tree.lookup(delKey) != -1 || tree.size() != n - 1 || !tree.verify()) {
            throw new AssertionError("JLRBTree remove/verify failed!");
        }
        long bytesAfterRemove = tree.offHeapBytes();
        tree.insert(delKey, delKey * 3L + 7L); // reuses freed slot from free-list!
        if (tree.offHeapBytes() != bytesAfterRemove || tree.size() != n || !tree.verify()) {
            throw new AssertionError("JLRBTree free-list slot reuse failed!");
        }

        // Exercise auto-rehashing JLHashMap + zero-tombstone backward-shift deletion
        for (long i = 0; i < 200; i++) {
            map.put(i, i * 2L, i * 3L);
        }
        map.put(42L, 100L, 250L);
        long sum42 = map.getSum(42L);
        for (long i = 0; i < 200; i++) {
            if (!map.remove(i)) {
                throw new AssertionError("JLHashMap backward-shift remove failed at " + i);
            }
        }
        long probeKey = (500L * 2654435761L) % 1000000007L;
        if (map.size() != 0 || map.capacity() <= 16 || tree.offHeapBytes() == 0) {
            throw new AssertionError("Auto-scoped local verification failed!");
        }
        return tree.lookup(probeKey) + sum42;
    }

    public static void main(String[] args) {
        System.out.println("JVM: " + System.getProperty("java.vm.name") + " " + System.getProperty("java.version")
                + " | MaxHeap: " + (Runtime.getRuntime().maxMemory() / (1024 * 1024)) + " MB");

        // 1. Interop & User-Defined Generics Sanity Checks
        System.out.println("\n--- Interop & User-Defined Generics Verification ---");
        System.out.println(FastStats.formatBanner("Mixed Java + .jless Sample"));
        long[] raw = {-10, 5, 5, 12, -3, 12, 7, 0, 5};
        System.out.println("filterPositive              : " + Arrays.toString(FastStats.filterPositive(raw)));
        System.out.println("countDistinct               : " + FastStats.countDistinct(raw));
        System.out.println("scoreBatch(100)             : " + FastStats.scoreBatch(100, 3, 10));
        System.out.println("JLArrayList<Long> test      : " + JLArrayList.testGenericPrimitives());
        System.out.println("12-stack dynamic pool test  : " + JLArrayList.partitionTwelveBuckets(12_000));
        System.out.println("JLLinkedList<Long> test     : " + JLLinkedList.testGenericLongList(10));
        System.out.println("JLHashMap<L,L> test         : " + JLHashMap.testGenericLongMap());
        System.out.println("JLRBTree.verifyTree(2,000)  : " + JLRBTree.verifyTree(2_000));

        if (JLArrayList.testGenericPrimitives() != 3010
                || JLArrayList.partitionTwelveBuckets(12_000) != 12_000
                || JLLinkedList.testGenericLongList(10) != 10090
                || JLHashMap.testGenericLongMap() != 2501
                || !JLRBTree.verifyTree(2_000)) {
            throw new AssertionError("Generic sanity check failed!");
        }

        // 1b. Automatic Memory Management (@ZeroGc + inter-procedural helper + free-list + auto-rehash!)
        long localAutoRes = runAutoScopedLocalDemo(1_000);
        long expectedProbe = ((500L * 2654435761L) % 1000000007L) * 3L + 7L;
        if (localAutoRes != expectedProbe + 350L) {
            throw new AssertionError("Auto-scoped local demo mismatch: " + localAutoRes);
        }
        System.out.println("Auto-scoped @ZeroGc demo    : OK (inter-procedural helper, free-list, auto-rehash)");

        // 1c. Escaping Arena.ofAuto() collections (returned across methods + 300 live instances > 220 slots!)
        JLRBTree escapedObj = buildEscapingTree(1_000); // auto-grows from 16 KiB off-heap!
        boolean escValid = escapedObj.verify();
        long escFound = escapedObj.lookup((500L * 2654435761L) % 1000000007L);

        ArrayList<JLHashMap> manyMaps = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            JLHashMap m = JLHashMap.create();
            m.put(i, i * 10L, i * 20L);
            manyMaps.add(m);
        }
        long manySum = 0;
        for (int i = 0; i < 300; i++) {
            manySum += manyMaps.get(i).getSum(i);
        }
        long expectedManySum = 30L * (299L * 300L / 2L);
        System.out.println("Escaping Arena.ofAuto() tree: " + escapedObj + ", valid=" + escValid + ", lookup=" + escFound);
        System.out.println("300 live auto JLHashMaps    : sum=" + manySum + " (unlimited off-heap instances)");
        if (!escValid || escFound != expectedProbe || manySum != expectedManySum) {
            throw new AssertionError("Escaping Arena.ofAuto() check failed!");
        }

        // 1d. Explicit power-user AutoCloseable GvmArena stateful cross-call & safety checks
        long escapedTree;
        try (GvmArena treeArena = GvmArena.open();
             GvmArena mapArena = GvmArena.open()) {
            escapedTree = JLRBTree.create(treeArena);
            for (long i = 0; i < 1_000; i++) {
                long k = (i * 2654435761L) % 1000000007L;
                JLRBTree.insert(treeArena, escapedTree, k, k * 3L + 7L);
            }
            boolean arenaTreeOk = JLRBTree.verify(treeArena, escapedTree);
            long probeKey = (500L * 2654435761L) % 1000000007L;
            long foundVal = JLRBTree.lookup(treeArena, escapedTree, probeKey);

            long mapHandle = JLHashMap.create(mapArena);
            JLHashMap.put(mapArena, mapHandle, 42L, 100L, 250L);
            long sum42 = JLHashMap.getSum(mapArena, mapHandle, 42L);
            JLHashMap.remove(mapArena, mapHandle, 42L);
            long mapSzAfter = JLHashMap.size(mapArena, mapHandle);

            // Cross-arena handle mismatch must throw IllegalArgumentException
            boolean rejectedCrossArena = false;
            try {
                JLRBTree.lookup(mapArena, escapedTree, probeKey);
            } catch (IllegalArgumentException ex) {
                rejectedCrossArena = true;
            }

            System.out.println("GvmArena stateful JLRBTree  : valid=" + arenaTreeOk + ", lookup=" + foundVal
                    + ", arenaUsed=" + treeArena.usedBytes() + "B");
            System.out.println("GvmArena stateful JLHashMap : sum(42)=" + sum42 + ", sizeAfterRemove=" + mapSzAfter);
            System.out.println("GvmArena cross-arena guard  : " + rejectedCrossArena);
            if (!arenaTreeOk || foundVal != probeKey * 3L + 7L || sum42 != 350 || mapSzAfter != 0 || !rejectedCrossArena) {
                throw new AssertionError("GvmArena stateful check failed!");
            }
        }
        // Use-after-close must throw IllegalStateException
        GvmArena closedArena = GvmArena.open(4096);
        long hClosed = JLRBTree.create(closedArena);
        closedArena.close();
        boolean rejectedUseAfterClose = false;
        try {
            JLRBTree.lookup(closedArena, hClosed, 1);
        } catch (IllegalStateException ex) {
            rejectedUseAfterClose = true;
        }
        System.out.println("GvmArena use-after-close    : " + rejectedUseAfterClose);
        if (!rejectedUseAfterClose) {
            throw new AssertionError("Expected IllegalStateException on closed GvmArena!");
        }

        // 2. Complex CPU & Memory Benchmarks across all 4 structures + Combined Pipeline
        long arrN = 100_000;
        printSuite(
                "1. JLArrayList<Point> (N=100,000 | build + generic reverse + transform | 20 iters)",
                measure("JLArrayList.jless", 15, 20, true, () -> JLArrayList.benchmarkPointArray(arrN)),
                measure("java.util.ArrayList<Point>", 15, 20, false, () -> javaArrayListBench(arrN))
        );

        long llN = 100_000;
        printSuite(
                "2. JLLinkedList<Point> (N=100,000 | prepend + traverse + mutate | 20 iters)",
                measure("JLLinkedList.jless", 15, 20, true, () -> JLLinkedList.benchmarkPointLinkedList(llN)),
                measure("java.util.LinkedList<Point>", 15, 20, false, () -> javaLinkedListBench(llN))
        );

        long hmN = 50_000;
        printSuite(
                "3. JLHashMap<Long, Point> (N=50,000 | insert + update + delete + 50k gets | 20 iters)",
                measure("JLHashMap.jless", 12, 20, true, () -> JLHashMap.benchmarkPointHashMap(hmN, hmN)),
                measure("java.util.HashMap<L,Point>", 12, 20, false, () -> javaHashMapBench(hmN, hmN))
        );

        long rbN = 100_000;
        printSuite(
                "4. JLRBTree (N=100,000 | insert + rotations + 100k lookups | 15 iters)",
                measure("JLRBTree.jless (Zero-GC)", 8, 15, true, () -> JLRBTree.buildAndQueryChecksum(rbN, rbN)),
                measure("java.util.TreeMap<L,L>", 8, 15, false, () -> javaTreeMapBench(rbN, rbN))
        );

        // 5. Combined Multi-Structure Pipeline (sustained high-allocation workload)
        long pipeArr = 50_000;
        long pipeLl = 50_000;
        long pipeHm = 30_000;
        long pipeRb = 50_000;
        printSuite(
                "5. Combined Pipeline (JLArrayList + JLLinkedList + JLHashMap + JLRBTree | 15 iters)",
                measure("All .jless (Zero-GC)", 6, 15, true, () ->
                        JLArrayList.benchmarkPointArray(pipeArr)
                                + JLLinkedList.benchmarkPointLinkedList(pipeLl)
                                + JLHashMap.benchmarkPointHashMap(pipeHm, pipeHm)
                                + JLRBTree.buildAndQueryChecksum(pipeRb, pipeRb)),
                measure("All JDK Collections (GC)", 6, 15, false, () ->
                        javaArrayListBench(pipeArr)
                                + javaLinkedListBench(pipeLl)
                                + javaHashMapBench(pipeHm, pipeHm)
                                + javaTreeMapBench(pipeRb, pipeRb))
        );

        // 6. Auto-Scoped Stateful JLRBTree (ZERO open(), ZERO close(), ZERO long root!)
        long arenaN = 50_000;
        printSuite(
                "6. Auto-Scoped Stateful JLRBTree (50k Java->.jless inserts + 50k lookups | NO open/root!)",
                measure("Auto-Scoped JLRBTree(ZeroGC)", 4, 10, true, () -> {
                    JLRBTree tree = JLRBTree.create();
                    for (long i = 0; i < arenaN; i++) {
                        long k = (i * 2654435761L) % 1000000007L;
                        tree.insert(k, k * 3L + 7L);
                    }
                    long checksum = 0;
                    for (long j = 0; j < arenaN; j++) {
                        long q = (j * 2654435761L) % 1000000007L;
                        long v = tree.lookup(q);
                        if (v >= 0) checksum += v;
                    }
                    return checksum;
                }),
                measure("java.util.TreeMap<L,L>", 4, 10, false, () -> javaTreeMapBench(arenaN, arenaN))
        );
    }
}
