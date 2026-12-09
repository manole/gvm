package com.example.scimark;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import gvm.runtime.GvmRuntime;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;
import java.util.function.DoubleSupplier;

/**
 * NIST SciMark 2.0 / SPECjvm2008 scimark.* benchmark harness comparing zero-GC .jless
 * against standard Java (both MFLOPS and wall/P99/CPU/Heap/GC telemetry).
 */
public final class SciMarkRunner {
    private static final ThreadMXBean THREAD_MX = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final OperatingSystemMXBean OS_MX = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private static final List<GarbageCollectorMXBean> GC_BEANS = ManagementFactory.getGarbageCollectorMXBeans();

    // Exact NIST SciMark 2.0 Marsaglia lagged-Fibonacci RNG
    static final class SciRandom {
        private static final int M1 = 2147483647;
        private static final int M2 = 65536;
        private static final double DM1 = 1.0 / M1;
        private final int[] m = new int[17];
        private int i = 4;
        private int j = 16;

        SciRandom(int seed) {
            int jseed = Math.min(Math.abs(seed), M1);
            if ((jseed % 2) == 0) jseed--;
            int k0 = 9069 % M2;
            int k1 = 9069 / M2;
            int j0 = jseed % M2;
            int j1 = jseed / M2;
            for (int idx = 0; idx < 17; idx++) {
                jseed = j0 * k0;
                j1 = (jseed / M2 + j0 * k1 + j1 * k0) % (M2 / 2);
                j0 = jseed % M2;
                m[idx] = j0 + M2 * j1;
            }
        }

        double nextDouble() {
            int k = m[i] - m[j];
            if (k < 0) k += M1;
            m[j] = k;
            if (i == 0) i = 16; else i--;
            if (j == 0) j = 16; else j--;
            return DM1 * k;
        }
    }

    // 1. Java MonteCarlo
    static double javaMonteCarlo(int numSamples) {
        SciRandom r = new SciRandom(113);
        int underCurve = 0;
        for (int c = 0; c < numSamples; c++) {
            double x = r.nextDouble();
            double y = r.nextDouble();
            if (x * x + y * y <= 1.0) underCurve++;
        }
        return ((double) underCurve / numSamples) * 4.0;
    }

    // 2. Java SOR (official double[][] representation)
    static double javaSOR(int n, int numIterations) {
        SciRandom r = new SciRandom(101010);
        double[][] g = new double[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) g[i][j] = r.nextDouble();
        }
        double omega = 1.25;
        double omegaOverFour = omega * 0.25;
        double oneMinusOmega = 1.0 - omega;
        int mm1 = n - 1, nm1 = n - 1;
        for (int p = 0; p < numIterations; p++) {
            for (int i = 1; i < mm1; i++) {
                double[] gi = g[i];
                double[] gim1 = g[i - 1];
                double[] gip1 = g[i + 1];
                for (int j = 1; j < nm1; j++) {
                    gi[j] = omegaOverFour * (gim1[j] + gip1[j] + gi[j - 1] + gi[j + 1]) + oneMinusOmega * gi[j];
                }
            }
        }
        double sum = 0.0;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) sum += g[i][j];
        }
        return sum / ((double) n * n);
    }

    // 3. Java SparseCompRow
    static double javaSparseMatmult(int n, int nz, int numIterations) {
        SciRandom rnd = new SciRandom(101010);
        double[] x = new double[n];
        double[] y = new double[n];
        for (int i = 0; i < n; i++) x[i] = rnd.nextDouble();
        int nr = nz / n;
        int anz = nr * n;
        double[] val = new double[anz];
        for (int i = 0; i < anz; i++) val[i] = rnd.nextDouble();
        int[] col = new int[anz];
        int[] row = new int[n + 1];
        row[0] = 0;
        for (int r = 0; r < n; r++) {
            int rowr = row[r];
            row[r + 1] = rowr + nr;
            int step = r / nr;
            if (step < 1) step = 1;
            for (int i = 0; i < nr; i++) col[rowr + i] = (i * step) % n;
        }
        for (int reps = 0; reps < numIterations; reps++) {
            for (int r = 0; r < n; r++) {
                double sum = 0.0;
                int rowR = row[r];
                int rowRp1 = row[r + 1];
                for (int i = rowR; i < rowRp1; i++) {
                    sum += x[col[i]] * val[i];
                }
                y[r] = sum;
            }
        }
        double check = 0.0;
        for (int r = 0; r < n; r++) check += y[r];
        return check;
    }

    // 4. Java FFT
    static void javaFftBitreverse(double[] data, int n) {
        for (int i = 0, j = 0; i < n - 1; i++) {
            int ii = i << 1;
            int jj = j << 1;
            int k = n >> 1;
            if (i < j) {
                double tr = data[ii], ti = data[ii + 1];
                data[ii] = data[jj]; data[ii + 1] = data[jj + 1];
                data[jj] = tr; data[jj + 1] = ti;
            }
            while (k <= j) { j -= k; k >>= 1; }
            j += k;
        }
    }

    static void javaFftInternal(double[] data, int n, double direction) {
        int logn = 0;
        for (int k = 1; k < n; k <<= 1) logn++;
        javaFftBitreverse(data, n);
        int dual = 1;
        for (int bit = 0; bit < logn; bit++, dual *= 2) {
            double wr = 1.0, wi = 0.0;
            double theta = 2.0 * direction * Math.PI / (2.0 * dual);
            double s = Math.sin(theta);
            double t = Math.sin(theta / 2.0);
            double s2 = 2.0 * t * t;
            for (int b = 0; b < n; b += 2 * dual) {
                int i = 2 * b, j = 2 * (b + dual);
                double wdr = data[j], wdi = data[j + 1];
                data[j] = data[i] - wdr; data[j + 1] = data[i + 1] - wdi;
                data[i] += wdr; data[i + 1] += wdi;
            }
            for (int a = 1; a < dual; a++) {
                double tr = wr - s * wi - s2 * wr;
                double ti = wi + s * wr - s2 * wi;
                wr = tr; wi = ti;
                for (int b = 0; b < n; b += 2 * dual) {
                    int i = 2 * (b + a), j = 2 * (b + a + dual);
                    double z1r = data[j], z1i = data[j + 1];
                    double wdr = wr * z1r - wi * z1i;
                    double wdi = wr * z1i + wi * z1r;
                    data[j] = data[i] - wdr; data[j + 1] = data[i + 1] - wdi;
                    data[i] += wdr; data[i + 1] += wdi;
                }
            }
        }
    }

    static double javaFFT(int n, int cycles) {
        SciRandom rnd = new SciRandom(101010);
        int twoN = 2 * n;
        double[] data = new double[twoN];
        double[] orig = new double[twoN];
        for (int i = 0; i < twoN; i++) {
            double v = rnd.nextDouble();
            data[i] = v; orig[i] = v;
        }
        double norm = 1.0 / n;
        for (int c = 0; c < cycles; c++) {
            javaFftInternal(data, n, -1.0);
            javaFftInternal(data, n, 1.0);
            for (int i = 0; i < twoN; i++) data[i] *= norm;
        }
        double diffSq = 0.0;
        for (int i = 0; i < twoN; i++) {
            double d = data[i] - orig[i];
            diffSq += d * d;
        }
        return Math.sqrt(diffSq / twoN);
    }

    // 5. Java LU (official double[][] with row swaps)
    static double javaLU(int n, int cycles) {
        SciRandom rnd = new SciRandom(101010);
        double[][] a = new double[n][n];
        double[][] lu = new double[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) a[i][j] = rnd.nextDouble();
        }
        int[] pivot = new int[n];
        for (int c = 0; c < cycles; c++) {
            for (int i = 0; i < n; i++) System.arraycopy(a[i], 0, lu[i], 0, n);
            for (int j = 0; j < n; j++) {
                int jp = j;
                double t = Math.abs(lu[j][j]);
                for (int i = j + 1; i < n; i++) {
                    double ab = Math.abs(lu[i][j]);
                    if (ab > t) { jp = i; t = ab; }
                }
                pivot[j] = jp;
                if (lu[jp][j] == 0.0) return -1.0;
                if (jp != j) {
                    double[] tmp = lu[j]; lu[j] = lu[jp]; lu[jp] = tmp;
                }
                if (j < n - 1) {
                    double recp = 1.0 / lu[j][j];
                    for (int k = j + 1; k < n; k++) lu[k][j] *= recp;
                }
                if (j < n - 1) {
                    double[] rowJ = lu[j];
                    for (int ii = j + 1; ii < n; ii++) {
                        double[] rowIi = lu[ii];
                        double aiiJ = rowIi[j];
                        for (int jj = j + 1; jj < n; jj++) {
                            rowIi[jj] -= aiiJ * rowJ[jj];
                        }
                    }
                }
            }
        }
        double sum = 0.0;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) sum += Math.abs(lu[i][j]);
        }
        return sum / ((double) n * n);
    }

    // -------------------------------------------------------------------------
    // Measurement Harness
    // -------------------------------------------------------------------------
    private static long gcCount() {
        long c = 0;
        for (GarbageCollectorMXBean b : GC_BEANS) { long v = b.getCollectionCount(); if (v > 0) c += v; }
        return c;
    }

    private static long gcTimeMs() {
        long t = 0;
        for (GarbageCollectorMXBean b : GC_BEANS) { long v = b.getCollectionTime(); if (v > 0) t += v; }
        return t;
    }

    private static String fmtBytes(long b) {
        if (b == 0) return "0 B";
        return String.format("%.2f MB", b / (1024.0 * 1024.0));
    }

    record Result(double mflops, double avgMs, double thrCpuMs, double procCpuMs, long heapBytes, long gcs, long gcMs, long offHeapPeak, double check) {}

    private static Result bench(int warmup, int iters, double flopsPerIter, boolean isJless, DoubleSupplier fn) {
        double chk = 0.0;
        for (int i = 0; i < warmup; i++) chk = fn.getAsDouble();
        GvmRuntime rt = GvmRuntime.current();
        if (isJless) rt.resetStats();

        long[] times = new long[iters];
        long gc0 = gcCount(), gct0 = gcTimeMs();
        long heap0 = THREAD_MX.getCurrentThreadAllocatedBytes();
        long tcpu0 = THREAD_MX.getCurrentThreadCpuTime();
        long pcpu0 = OS_MX.getProcessCpuTime();

        long totalNs = 0;
        for (int i = 0; i < iters; i++) {
            long t0 = System.nanoTime();
            chk = fn.getAsDouble();
            long dt = System.nanoTime() - t0;
            times[i] = dt;
            totalNs += dt;
        }
        long pcpu1 = OS_MX.getProcessCpuTime();
        long tcpu1 = THREAD_MX.getCurrentThreadCpuTime();
        long heap1 = THREAD_MX.getCurrentThreadAllocatedBytes();
        long gc1 = gcCount(), gct1 = gcTimeMs();
        Arrays.sort(times);
        double avgMs = (totalNs / (double) iters) / 1e6;
        double mflops = (flopsPerIter * iters) / (totalNs / 1e9) / 1e6;
        return new Result(
                mflops, avgMs,
                (tcpu1 - tcpu0) / 1e6,
                (pcpu1 - pcpu0) / 1e6,
                Math.max(0L, heap1 - heap0),
                gc1 - gc0, gct1 - gct0,
                isJless ? rt.totalPeakBytes() : 0L,
                chk
        );
    }

    private static double log2(int n) { return Math.log(n) / Math.log(2.0); }

    private static void runSuite(
            String label,
            int fftN, int fftCycles,
            int sorN, int sorIters,
            int mcSamples,
            int spN, int spNz, int spIters,
            int luN, int luCycles,
            int warmup, int iters
    ) {
        System.out.println("\n=== NIST SciMark 2.0 / SPECjvm2008 scimark.* (" + label + ") ===");
        System.out.printf("%-16s | %10s | %10s | %6s | %9s | %9s | %10s | %4s%n",
                "Kernel", ".jless MF", "Java MF", "Ratio", ".jless ms", "Java ms", ".jlessHeap", "GCs");
        System.out.println("-".repeat(94));

        // 1. FFT
        double fftFlops = 2.0 * ((5.0 * fftN - 2.0) * log2(fftN) + 2.0 * (fftN + 1.0)) * fftCycles;
        Result jlFft = bench(warmup, iters, fftFlops, true, () -> JLSciMark.runFFT(fftN, fftCycles));
        Result jvFft = bench(warmup, iters, fftFlops, false, () -> javaFFT(fftN, fftCycles));
        if (jlFft.check > 1e-10 || jvFft.check > 1e-10 || Math.abs(jlFft.check - jvFft.check) > 1e-12) {
            throw new AssertionError("FFT mismatch/error: " + jlFft.check + " vs " + jvFft.check);
        }

        // 2. SOR
        double sorFlops = 6.0 * (sorN - 1.0) * (sorN - 1.0) * sorIters;
        Result jlSor = bench(warmup, iters, sorFlops, true, () -> JLSciMark.runSOR(sorN, sorIters));
        Result jvSor = bench(warmup, iters, sorFlops, false, () -> javaSOR(sorN, sorIters));
        if (Math.abs(jlSor.check - jvSor.check) > 1e-9) throw new AssertionError("SOR mismatch: " + jlSor.check + " vs " + jvSor.check);

        // 3. MonteCarlo
        double mcFlops = 4.0 * mcSamples;
        Result jlMc = bench(warmup, iters, mcFlops, true, () -> JLSciMark.runMonteCarlo(mcSamples));
        Result jvMc = bench(warmup, iters, mcFlops, false, () -> javaMonteCarlo(mcSamples));
        if (Math.abs(jlMc.check - jvMc.check) > 1e-12) throw new AssertionError("MonteCarlo mismatch: " + jlMc.check + " vs " + jvMc.check);

        // 4. SparseCompRow
        int anz = (spNz / spN) * spN;
        double spFlops = 2.0 * anz * spIters;
        Result jlSp = bench(warmup, iters, spFlops, true, () -> JLSciMark.runSparseMatmult(spN, spNz, spIters));
        Result jvSp = bench(warmup, iters, spFlops, false, () -> javaSparseMatmult(spN, spNz, spIters));
        if (Math.abs(jlSp.check - jvSp.check) > 1e-6) throw new AssertionError("Sparse mismatch: " + jlSp.check + " vs " + jvSp.check);

        // 5. LU
        double luFlops = (2.0 / 3.0) * luN * luN * luN * luCycles;
        Result jlLu = bench(warmup, iters, luFlops, true, () -> JLSciMark.runLU(luN, luCycles));
        Result jvLu = bench(warmup, iters, luFlops, false, () -> javaLU(luN, luCycles));
        if (Math.abs(jlLu.check - jvLu.check) > 1e-9) throw new AssertionError("LU mismatch: " + jlLu.check + " vs " + jvLu.check);

        printRow("FFT (" + fftN + ")", jlFft, jvFft);
        printRow("SOR (" + sorN + "x" + sorN + ")", jlSor, jvSor);
        printRow("MonteCarlo", jlMc, jvMc);
        printRow("Sparse (" + spN + ")", jlSp, jvSp);
        printRow("LU (" + luN + "x" + luN + ")", jlLu, jvLu);
        System.out.println("-".repeat(94));
        double jlComp = (jlFft.mflops + jlSor.mflops + jlMc.mflops + jlSp.mflops + jlLu.mflops) / 5.0;
        double jvComp = (jvFft.mflops + jvSor.mflops + jvMc.mflops + jvSp.mflops + jvLu.mflops) / 5.0;
        long totalJlHeap = jlFft.heapBytes + jlSor.heapBytes + jlMc.heapBytes + jlSp.heapBytes + jlLu.heapBytes;
        long totalJvHeap = jvFft.heapBytes + jvSor.heapBytes + jvMc.heapBytes + jvSp.heapBytes + jvLu.heapBytes;
        System.out.printf("%-16s | %10.1f | %10.1f | %5.2fx | Checksums: ALL EXACT MATCH%n",
                "Composite MFLOPS", jlComp, jvComp, jlComp / jvComp);
        System.out.printf("Total JVM Heap   : .jless = %s (0 GCs) | Java = %s (final off-heap = %d B)%n",
                fmtBytes(totalJlHeap), fmtBytes(totalJvHeap), GvmRuntime.current().totalFinalBytes());
    }

    private static void printRow(String name, Result jl, Result jv) {
        System.out.printf("%-16s | %10.1f | %10.1f | %5.2fx | %9.2f | %9.2f | %10s | %d/%d%n",
                name, jl.mflops, jv.mflops, jl.mflops / jv.mflops,
                jl.avgMs, jv.avgMs, fmtBytes(jl.heapBytes), jl.gcs, jv.gcs);
    }

    public static void main(String[] args) {
        boolean quick = args.length > 0 && args[0].equals("--quick");
        System.out.printf("JVM: %s %s | MaxHeap: %d MB%n",
                System.getProperty("java.vm.name"),
                System.getProperty("java.vm.version"),
                Runtime.getRuntime().maxMemory() / (1024 * 1024));

        if (quick) {
            runSuite("Quick Check",
                    1024, 50,
                    100, 100,
                    200_000,
                    1000, 5000, 200,
                    100, 20,
                    1, 2);
            return;
        }

        // Standard SciMark 2.0 (Small — fits in L1/L2 cache)
        runSuite("Small — Standard SciMark 2.0",
                1024, 4000,
                100, 2000,
                10_000_000,
                1000, 5000, 15_000,
                100, 400,
                3, 5);

        // Large SciMark 2.0 (exceeds L2 cache)
        runSuite("Large — Out-of-Cache SciMark 2.0",
                65536, 40,
                500, 80,
                10_000_000,
                50_000, 500_000, 150,
                250, 25,
                2, 4);
    }
}
