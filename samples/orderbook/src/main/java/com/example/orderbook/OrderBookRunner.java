package com.example.orderbook;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import gvm.runtime.GvmRuntime;
import gvm.runtime.ZeroGc;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * L3 Price-Time Priority (FIFO) Limit Order Book benchmark comparing zero-GC .jless
 * (JLLimitOrderBook, auto-scoped via @ZeroGc + GvmScopeOptimizer) against standard Java
 * (TreeMap + HashMap + doubly-linked Order queues) under G1GC and ZGC.
 */
public final class OrderBookRunner {
    private static final ThreadMXBean THREAD_MX = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final OperatingSystemMXBean OS_MX = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    private static final List<GarbageCollectorMXBean> GC_BEANS = ManagementFactory.getGarbageCollectorMXBeans();

    // -------------------------------------------------------------------------
    // Idiomatic Java L3 Limit Order Book (exact same matching & FIFO rules)
    // -------------------------------------------------------------------------
    static final class JavaLimitOrderBook {
        static final class Order {
            final long orderId;
            final int side; // 0 = BUY, 1 = SELL
            final long price;
            long qty;
            final PriceLevel level;
            Order prev;
            Order next;

            Order(long orderId, int side, long price, long qty, PriceLevel level) {
                this.orderId = orderId;
                this.side = side;
                this.price = price;
                this.qty = qty;
                this.level = level;
            }
        }

        static final class PriceLevel {
            final long price;
            long totalQty;
            Order head;
            Order tail;

            PriceLevel(long price) {
                this.price = price;
            }
        }

        private final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
        private final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        private final HashMap<Long, Order> orderById = new HashMap<>(65536);

        long tradeCount;
        long filledVolume;
        long notionalValue;
        long cancelledOrders;

        long placeOrder(int side, long orderId, long price, long qty) {
            long remaining = qty;
            long totalFilled = 0;
            TreeMap<Long, PriceLevel> oppBook = (side == 0) ? asks : bids;

            while (remaining > 0 && !oppBook.isEmpty()) {
                Map.Entry<Long, PriceLevel> best = oppBook.firstEntry();
                long oppPrice = best.getKey();
                if (side == 0 && oppPrice > price) break;
                if (side == 1 && oppPrice < price) break;

                PriceLevel lvl = best.getValue();
                Order ro = lvl.head;
                while (remaining > 0 && ro != null) {
                    long fill = Math.min(remaining, ro.qty);
                    remaining -= fill;
                    totalFilled += fill;
                    ro.qty -= fill;
                    lvl.totalQty -= fill;
                    tradeCount++;
                    filledVolume += fill;
                    notionalValue += fill * oppPrice;

                    if (ro.qty == 0) {
                        Order nxt = ro.next;
                        lvl.head = nxt;
                        if (nxt != null) nxt.prev = null;
                        else lvl.tail = null;
                        orderById.remove(ro.orderId);
                        ro = nxt;
                    }
                }
                if (lvl.head == null) {
                    oppBook.remove(oppPrice);
                }
            }

            if (remaining > 0) {
                TreeMap<Long, PriceLevel> ownBook = (side == 0) ? bids : asks;
                PriceLevel lvl = ownBook.get(price);
                if (lvl == null) {
                    lvl = new PriceLevel(price);
                    ownBook.put(price, lvl);
                }
                Order ord = new Order(orderId, side, price, remaining, lvl);
                if (lvl.tail != null) {
                    lvl.tail.next = ord;
                    ord.prev = lvl.tail;
                } else {
                    lvl.head = ord;
                }
                lvl.tail = ord;
                lvl.totalQty += remaining;
                orderById.put(orderId, ord);
            }
            return totalFilled;
        }

        boolean cancelOrder(long orderId) {
            Order ord = orderById.remove(orderId);
            if (ord == null) return false;
            PriceLevel lvl = ord.level;
            if (ord.prev != null) ord.prev.next = ord.next;
            else lvl.head = ord.next;
            if (ord.next != null) ord.next.prev = ord.prev;
            else lvl.tail = ord.prev;
            lvl.totalQty -= ord.qty;
            cancelledOrders++;
            if (lvl.head == null) {
                ((ord.side == 0) ? bids : asks).remove(ord.price);
            }
            return true;
        }

        long bestBid() { return bids.isEmpty() ? -1L : bids.firstKey(); }
        long bestAsk() { return asks.isEmpty() ? -1L : asks.firstKey(); }
        long restingOrders() { return orderById.size(); }
    }

    // -------------------------------------------------------------------------
    // Deterministic Realistic Market Feed (Pre-generated to isolate book cost)
    // -------------------------------------------------------------------------
    static final class Feed {
        final byte[] op;       // 0 = PLACE, 1 = CANCEL
        final byte[] side;     // 0 = BUY, 1 = SELL
        final long[] orderId;
        final long[] price;
        final long[] qty;
        final int length;

        Feed(int count) {
            this.length = count;
            this.op = new byte[count];
            this.side = new byte[count];
            this.orderId = new long[count];
            this.price = new long[count];
            this.qty = new long[count];

            long rng = 0x5DEECE66DL;
            long mid = 100_000L;
            long nextId = 1L;
            int seedCount = Math.min(4000, count / 10);

            // Track a ring buffer of recent order IDs for realistic cancel targeting
            int ringCap = 16384;
            long[] recentIds = new long[ringCap];
            int ringWrite = 0;

            for (int i = 0; i < count; i++) {
                rng = rng * 6364136223846793005L + 1442695040888963407L;
                long r1 = (rng >>> 17) & 0x7FFFFFFFL;
                rng = rng * 6364136223846793005L + 1442695040888963407L;
                long r2 = (rng >>> 17) & 0x7FFFFFFFL;

                if (i % 25 == 0 && i >= seedCount) {
                    mid += (r1 % 5) - 2;
                    if (mid < 90_000L) mid = 90_000L;
                    if (mid > 110_000L) mid = 110_000L;
                }

                if (i < seedCount) {
                    // Initial passive liquidity around mid
                    byte s = (byte) (i & 1);
                    long spread = 1 + (r1 % 120);
                    long p = (s == 0) ? (mid - spread) : (mid + spread);
                    long q = 10 + (r2 % 200);
                    long id = nextId++;
                    op[i] = 0;
                    side[i] = s;
                    orderId[i] = id;
                    price[i] = p;
                    qty[i] = q;
                    recentIds[ringWrite++ & (ringCap - 1)] = id;
                } else {
                    long action = r1 % 100;
                    if (action < 36) {
                        // 36% cancel of a recent order
                        op[i] = 1;
                        int lookback = 1 + (int) (r2 % Math.min(ringWrite, ringCap - 1));
                        orderId[i] = recentIds[(ringWrite - lookback) & (ringCap - 1)];
                    } else if (action < 62) {
                        // 26% aggressive / marketable crossing limit order
                        byte s = (byte) ((r1 >>> 8) & 1);
                        long cross = 1 + (r2 % 20);
                        long p = (s == 0) ? (mid + cross) : (mid - cross);
                        long q = 20 + ((r2 >>> 6) % 280);
                        long id = nextId++;
                        op[i] = 0;
                        side[i] = s;
                        orderId[i] = id;
                        price[i] = p;
                        qty[i] = q;
                        recentIds[ringWrite++ & (ringCap - 1)] = id;
                    } else {
                        // 38% passive limit order near touch
                        byte s = (byte) ((r1 >>> 8) & 1);
                        long spread = 1 + (r2 % 22);
                        long p = (s == 0) ? (mid - spread) : (mid + spread);
                        long q = 10 + ((r2 >>> 6) % 180);
                        long id = nextId++;
                        op[i] = 0;
                        side[i] = s;
                        orderId[i] = id;
                        price[i] = p;
                        qty[i] = q;
                        recentIds[ringWrite++ & (ringCap - 1)] = id;
                    }
                }
            }
        }
    }

    record Summary(long trades, long volume, long notional, long cancels, long resting, long bestBid, long bestAsk) {}

    // Auto-scoped @ZeroGc .jless session (rewritten by GvmScopeOptimizer to pooled zero-branch $pooled calls!)
    @ZeroGc
    static void runJlessSession(Feed f, long[] outSummary, long[] latNs) {
        JLLimitOrderBook book = JLLimitOrderBook.create(131072);
        byte[] op = f.op;
        byte[] side = f.side;
        long[] oid = f.orderId;
        long[] price = f.price;
        long[] qty = f.qty;
        int n = f.length;

        if (latNs == null) {
            for (int i = 0; i < n; i++) {
                if (op[i] == 0) {
                    book.placeOrder(side[i], oid[i], price[i], qty[i]);
                } else {
                    book.cancelOrder(oid[i]);
                }
            }
        } else {
            for (int i = 0; i < n; i++) {
                long t0 = System.nanoTime();
                if (op[i] == 0) {
                    book.placeOrder(side[i], oid[i], price[i], qty[i]);
                } else {
                    book.cancelOrder(oid[i]);
                }
                latNs[i] = System.nanoTime() - t0;
            }
        }
        outSummary[0] = book.tradeCount();
        outSummary[1] = book.filledVolume();
        outSummary[2] = book.notionalValue();
        outSummary[3] = book.cancelledOrders();
        outSummary[4] = book.restingOrders();
        outSummary[5] = book.bestBid();
        outSummary[6] = book.bestAsk();
    }

    static Summary runJavaSession(Feed f, long[] latNs) {
        JavaLimitOrderBook book = new JavaLimitOrderBook();
        byte[] op = f.op;
        byte[] side = f.side;
        long[] oid = f.orderId;
        long[] price = f.price;
        long[] qty = f.qty;
        int n = f.length;

        if (latNs == null) {
            for (int i = 0; i < n; i++) {
                if (op[i] == 0) {
                    book.placeOrder(side[i], oid[i], price[i], qty[i]);
                } else {
                    book.cancelOrder(oid[i]);
                }
            }
        } else {
            for (int i = 0; i < n; i++) {
                long t0 = System.nanoTime();
                if (op[i] == 0) {
                    book.placeOrder(side[i], oid[i], price[i], qty[i]);
                } else {
                    book.cancelOrder(oid[i]);
                }
                latNs[i] = System.nanoTime() - t0;
            }
        }
        return new Summary(
                book.tradeCount, book.filledVolume, book.notionalValue,
                book.cancelledOrders, book.restingOrders(), book.bestBid(), book.bestAsk()
        );
    }

    private static Summary toSummary(long[] s) {
        return new Summary(s[0], s[1], s[2], s[3], s[4], s[5], s[6]);
    }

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

    private static long pct(long[] sorted, double p) {
        int idx = Math.min(sorted.length - 1, (int) (sorted.length * p));
        return sorted[idx];
    }

    public static void main(String[] args) {
        int throughputEvents = args.length > 0 ? Integer.parseInt(args[0]) : 1_000_000;
        int throughputIters = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        int latencyEvents = args.length > 2 ? Integer.parseInt(args[2]) : 500_000;

        String gcNames = String.join(", ", GC_BEANS.stream().map(GarbageCollectorMXBean::getName).toList());
        System.out.printf("JVM: %s %s | MaxHeap: %d MB | GC: %s%n",
                System.getProperty("java.vm.name"),
                System.getProperty("java.vm.version"),
                Runtime.getRuntime().maxMemory() / (1024 * 1024),
                gcNames);

        Feed feed = new Feed(throughputEvents);
        long[] jlSumArr = new long[7];

        // 1. Exact 7-way correctness verification
        runJlessSession(feed, jlSumArr, null);
        Summary jlCheck = toSummary(jlSumArr);
        Summary jvCheck = runJavaSession(feed, null);
        if (!jlCheck.equals(jvCheck)) {
            throw new AssertionError("Order book mismatch!\n  .jless: " + jlCheck + "\n  Java  : " + jvCheck);
        }
        System.out.printf("Verified exact 7-way book match (%d events): trades=%d, vol=%d, cancels=%d, resting=%d, bid=%d, ask=%d%n",
                throughputEvents, jlCheck.trades, jlCheck.volume, jlCheck.cancels,
                jlCheck.resting, jlCheck.bestBid, jlCheck.bestAsk);

        // 2. Warmup
        for (int w = 0; w < 2; w++) {
            runJlessSession(feed, jlSumArr, null);
            runJavaSession(feed, null);
        }

        // 3. Throughput & GC Pressure Benchmark
        GvmRuntime rt = GvmRuntime.current();
        rt.resetStats();
        long gc0 = gcCount(), gct0 = gcTimeMs();
        long h0 = THREAD_MX.getCurrentThreadAllocatedBytes();
        long tc0 = THREAD_MX.getCurrentThreadCpuTime();
        long pc0 = OS_MX.getProcessCpuTime();
        long t0 = System.nanoTime();
        for (int i = 0; i < throughputIters; i++) {
            runJlessSession(feed, jlSumArr, null);
        }
        long jlNs = System.nanoTime() - t0;
        long jlProcCpu = OS_MX.getProcessCpuTime() - pc0;
        long jlThrCpu = THREAD_MX.getCurrentThreadCpuTime() - tc0;
        long jlHeap = Math.max(0L, THREAD_MX.getCurrentThreadAllocatedBytes() - h0);
        long jlGcs = gcCount() - gc0;
        long jlGcMs = gcTimeMs() - gct0;
        long jlPeakOffHeap = rt.totalPeakBytes();
        long jlFinalOffHeap = rt.totalFinalBytes();

        gc0 = gcCount(); gct0 = gcTimeMs();
        h0 = THREAD_MX.getCurrentThreadAllocatedBytes();
        tc0 = THREAD_MX.getCurrentThreadCpuTime();
        pc0 = OS_MX.getProcessCpuTime();
        t0 = System.nanoTime();
        for (int i = 0; i < throughputIters; i++) {
            runJavaSession(feed, null);
        }
        long jvNs = System.nanoTime() - t0;
        long jvProcCpu = OS_MX.getProcessCpuTime() - pc0;
        long jvThrCpu = THREAD_MX.getCurrentThreadCpuTime() - tc0;
        long jvHeap = Math.max(0L, THREAD_MX.getCurrentThreadAllocatedBytes() - h0);
        long jvGcs = gcCount() - gc0;
        long jvGcMs = gcTimeMs() - gct0;

        double totalOps = (double) throughputEvents * throughputIters;
        double jlOpsSec = totalOps / (jlNs / 1e9);
        double jvOpsSec = totalOps / (jvNs / 1e9);

        System.out.printf("%n=== L3 Limit Order Book Throughput (%d events x %d runs = %.1fM orders) ===%n",
                throughputEvents, throughputIters, totalOps / 1e6);
        System.out.printf("%-26s | %11s | %8s | %9s | %9s | %10s | %4s | %6s | %9s%n",
                "Implementation", "Orders/sec", "Avg ms", "ThrCPU ms", "ProcCPUms", "JVM Heap", "GCs", "GC ms", "OffHeapPk");
        System.out.println("-".repeat(116));
        System.out.printf("%-26s | %11.0f | %8.1f | %9.1f | %9.1f | %10s | %4d | %6d | %9s%n",
                "JLLimitOrderBook (@ZeroGc)", jlOpsSec, (jlNs / (double) throughputIters) / 1e6,
                jlThrCpu / 1e6, jlProcCpu / 1e6, fmtBytes(jlHeap), jlGcs, jlGcMs, fmtBytes(jlPeakOffHeap));
        System.out.printf("%-26s | %11.0f | %8.1f | %9.1f | %9.1f | %10s | %4d | %6d | %9s%n",
                "Java LimitOrderBook (GC)", jvOpsSec, (jvNs / (double) throughputIters) / 1e6,
                jvThrCpu / 1e6, jvProcCpu / 1e6, fmtBytes(jvHeap), jvGcs, jvGcMs, "-");
        System.out.printf("  -> Throughput speedup = %.2fx | ThrCPU ratio = %.2fx | ProcCPU ratio = %.2fx | .jless Heap = %s (final off-heap = %d B)%n",
                jlOpsSec / jvOpsSec,
                jvThrCpu / (double) Math.max(1L, jlThrCpu),
                jvProcCpu / (double) Math.max(1L, jlProcCpu),
                fmtBytes(jlHeap), jlFinalOffHeap);

        // 4. Per-Order Tail Latency Distribution (ns / us)
        Feed latFeed = new Feed(latencyEvents);
        long[] jlLat = new long[latencyEvents];
        long[] jvLat = new long[latencyEvents];
        // Warmup latency paths
        runJlessSession(latFeed, jlSumArr, jlLat);
        runJavaSession(latFeed, jvLat);

        long jlLatHeap0 = THREAD_MX.getCurrentThreadAllocatedBytes();
        long jlLatGc0 = gcCount();
        runJlessSession(latFeed, jlSumArr, jlLat);
        long jlLatHeap = Math.max(0L, THREAD_MX.getCurrentThreadAllocatedBytes() - jlLatHeap0);
        long jlLatGcs = gcCount() - jlLatGc0;

        long jvLatHeap0 = THREAD_MX.getCurrentThreadAllocatedBytes();
        long jvLatGc0 = gcCount();
        runJavaSession(latFeed, jvLat);
        long jvLatHeap = Math.max(0L, THREAD_MX.getCurrentThreadAllocatedBytes() - jvLatHeap0);
        long jvLatGcs = gcCount() - jvLatGc0;

        Arrays.sort(jlLat);
        Arrays.sort(jvLat);

        System.out.printf("%n=== Per-Order Latency Distribution (%d orders, in microseconds) ===%n", latencyEvents);
        System.out.printf("%-26s | %8s | %8s | %8s | %9s | %9s | %10s | %4s%n",
                "Implementation", "P50 us", "P90 us", "P99 us", "P99.9 us", "P99.99 us", "Max us", "GCs");
        System.out.println("-".repeat(102));
        System.out.printf("%-26s | %8.3f | %8.3f | %8.3f | %9.3f | %9.3f | %10.2f | %4d%n",
                "JLLimitOrderBook (@ZeroGc)",
                pct(jlLat, 0.50) / 1e3, pct(jlLat, 0.90) / 1e3, pct(jlLat, 0.99) / 1e3,
                pct(jlLat, 0.999) / 1e3, pct(jlLat, 0.9999) / 1e3, jlLat[latencyEvents - 1] / 1e3, jlLatGcs);
        System.out.printf("%-26s | %8.3f | %8.3f | %8.3f | %9.3f | %9.3f | %10.2f | %4d%n",
                "Java LimitOrderBook (GC)",
                pct(jvLat, 0.50) / 1e3, pct(jvLat, 0.90) / 1e3, pct(jvLat, 0.99) / 1e3,
                pct(jvLat, 0.999) / 1e3, pct(jvLat, 0.9999) / 1e3, jvLat[latencyEvents - 1] / 1e3, jvLatGcs);
        System.out.printf("  -> P99.9 speedup = %.2fx | P99.99 speedup = %.2fx | Max spike reduction = %.2fx | .jless Heap = %s (Java = %s)%n",
                pct(jvLat, 0.999) / (double) Math.max(1L, pct(jlLat, 0.999)),
                pct(jvLat, 0.9999) / (double) Math.max(1L, pct(jlLat, 0.9999)),
                jvLat[latencyEvents - 1] / (double) Math.max(1L, jlLat[latencyEvents - 1]),
                fmtBytes(jlLatHeap), fmtBytes(jvLatHeap));
    }
}
