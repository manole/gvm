package gvm.runtime;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/**
 * First-class off-heap arena supporting three automatic/explicit lifecycle modes:
 *
 * 1. Explicit scoped arena (`GvmArena.open()`): `AutoCloseable`, confined to creating thread,
 *    auto-growing off-heap slab, deterministic O(1) teardown via `try-with-resources`.
 * 2. Pooled scope arena (`GvmArena.acquirePooled()` / `releasePooled()`): automatically injected
 *    by `GvmScopeOptimizer` for non-escaping locals in regular Java. Zero JVM heap allocation,
 *    zero native malloc/free after warmup, O(1) reset on scope exit.
 * 3. Auto-GC off-heap arena (`GvmArena.openAuto()`): backed by FFM `Arena.ofAuto()`. Used
 *    automatically when a `.jless` collection escapes to a heap field, return value, or collection.
 *    All elements stay 100% off-heap (auto-growing slab), unlimited live instances via ephemeral
 *    slot binding (S252), cross-thread handoff safe, and automatically freed by the JVM GC with
 *    zero manual `close()`.
 */
public final class GvmArena implements AutoCloseable {
    public static final long DEFAULT_ARENA_BYTES = 64L * 1024L;
    public static final long INITIAL_AUTO_BYTES = 16L * 1024L;
    public static final long INITIAL_POOLED_BYTES = 64L * 1024L;

    private final boolean autoManaged;
    private final boolean pooled;
    private final GvmRuntime ownerRuntime; // null for autoManaged (binds to calling thread's runtime)
    private Arena nativeArena;
    private MemorySegment segment;
    private long capacity;
    private final int stackId;
    private boolean closed;

    // Saved cursor state for autoManaged arenas when unbound from GvmRuntime.AUTO_STACK_ID
    private long savedSp;
    private long savedPeak;
    private long savedOpenVecHdr = -1L;
    private long savedOpenVecLen = 0L;

    // Constructor for confined (explicit or pooled) arenas
    GvmArena(GvmRuntime rt, long initialBytes, boolean pooled) {
        long cap = Math.max(4096L, (initialBytes + 7L) & ~7L);
        this.autoManaged = false;
        this.pooled = pooled;
        this.ownerRuntime = rt;
        this.nativeArena = Arena.ofConfined();
        this.segment = nativeArena.allocate(cap, 8);
        this.capacity = cap;
        this.stackId = rt.attachArena(this, segment, cap);
        this.closed = false;
    }

    // Constructor for auto-GC off-heap arenas (`Arena.ofAuto()`)
    private GvmArena(long initialBytes) {
        long cap = Math.max(4096L, (initialBytes + 7L) & ~7L);
        this.autoManaged = true;
        this.pooled = false;
        this.ownerRuntime = null;
        this.nativeArena = Arena.ofAuto();
        this.segment = nativeArena.allocate(cap, 8);
        this.capacity = cap;
        this.stackId = GvmRuntime.AUTO_STACK_ID;
        this.closed = false;
    }

    public static GvmArena open() {
        return open(DEFAULT_ARENA_BYTES);
    }

    public static GvmArena open(long initialBytes) {
        return new GvmArena(GvmRuntime.current(), initialBytes, false);
    }

    /**
     * Opens a GC-managed off-heap arena backed by `Arena.ofAuto()`.
     * Never requires manual `close()`, supports unlimited live instances, and auto-grows on demand.
     */
    public static GvmArena openAuto() {
        return new GvmArena(INITIAL_AUTO_BYTES);
    }

    public static GvmArena openAuto(long initialBytes) {
        return new GvmArena(initialBytes);
    }

    /**
     * Acquires a warm pooled arena from the current thread's pool (O(1), 0 B heap after warmup).
     * Automatically inserted by `GvmScopeOptimizer` for non-escaping local collections.
     */
    public static GvmArena acquirePooled() {
        return GvmRuntime.current().acquirePooledArena();
    }

    /**
     * Resets `sp = 0` in O(1) and returns a pooled arena to the current thread's pool.
     */
    public static void releasePooled(GvmArena arena) {
        if (arena != null) {
            arena.ownerRuntime.releasePooledArena(arena);
        }
    }

    public boolean isAutoManaged() {
        return autoManaged;
    }

    public boolean isPooled() {
        return pooled;
    }

    /**
     * Hot-path entry hook emitted into .jless arena bridges.
     * - Confined/pooled: checks open and returns ownerRuntime directly (zero ThreadLocal lookup).
     * - Auto-managed: ephemerally mounts this arena onto current thread's AUTO_STACK_ID (S252).
     */
    public GvmRuntime enterRuntime() {
        if (!autoManaged) {
            if (closed) {
                throw new IllegalStateException("GvmArena has already been closed");
            }
            return ownerRuntime;
        }
        GvmRuntime rt = GvmRuntime.current();
        rt.bindAutoArena(this);
        return rt;
    }

    public int enterStackId() {
        return stackId;
    }

    /** Zero-branch fast path for GvmScopeOptimizer-verified local pooled arenas. */
    public GvmRuntime pooledRuntime() {
        return ownerRuntime;
    }

    /** Zero-branch fast path for GvmScopeOptimizer-verified local pooled arenas. */
    public int pooledStackId() {
        return stackId;
    }

    /**
     * Hot-path exit hook emitted into .jless arena bridges.
     * - Confined/pooled: no-op (eliminated by HotSpot C2).
     * - Auto-managed: snapshots updated cursor/segment and unbinds AUTO_STACK_ID so GvmRuntime
     *   retains zero strong references to this arena.
     */
    public void leave(GvmRuntime rt) {
        if (autoManaged) {
            rt.unbindAutoArena(this);
        }
    }

    /**
     * Transparently grows this arena's backing off-heap segment (2x) while preserving all
     * existing relative handles (`(sid << 56) | offset`).
     */
    void grow(long minBytes, GvmRuntime rt) {
        long newCap = Math.max(capacity * 2L, (minBytes + 4095L) & ~4095L);
        long liveBytes = rt.sp[stackId];
        if (autoManaged) {
            Arena newNat = Arena.ofAuto();
            MemorySegment newSeg = newNat.allocate(newCap, 8);
            if (liveBytes > 0) {
                MemorySegment.copy(segment, 0L, newSeg, 0L, liveBytes);
            }
            this.nativeArena = newNat;
            this.segment = newSeg;
            this.capacity = newCap;
        } else {
            Arena newNat = Arena.ofConfined();
            MemorySegment newSeg = newNat.allocate(newCap, 8);
            if (liveBytes > 0) {
                MemorySegment.copy(segment, 0L, newSeg, 0L, liveBytes);
            }
            this.nativeArena.close();
            this.nativeArena = newNat;
            this.segment = newSeg;
            this.capacity = newCap;
        }
        rt.stacks[stackId] = this.segment;
        rt.stackCapacities[stackId] = this.capacity;
    }

    // Package-private helpers for ephemeral auto-arena mount/unmount on S252
    MemorySegment segment() { return segment; }
    long capacity() { return capacity; }
    long savedSp() { return savedSp; }
    long savedPeak() { return savedPeak; }
    long savedOpenVecHdr() { return savedOpenVecHdr; }
    long savedOpenVecLen() { return savedOpenVecLen; }

    void snapshotFromRuntime(GvmRuntime rt) {
        this.savedSp = rt.sp[GvmRuntime.AUTO_STACK_ID];
        this.savedPeak = rt.peak[GvmRuntime.AUTO_STACK_ID];
        this.savedOpenVecHdr = rt.openVecHdr[GvmRuntime.AUTO_STACK_ID];
        this.savedOpenVecLen = rt.openVecLen[GvmRuntime.AUTO_STACK_ID];
    }

    public GvmRuntime runtime() {
        return autoManaged ? GvmRuntime.current() : ownerRuntime;
    }

    public void reset() {
        ensureOpen();
        if (autoManaged) {
            this.savedSp = 0L;
            this.savedOpenVecHdr = -1L;
            this.savedOpenVecLen = 0L;
            return;
        }
        ownerRuntime.sp[stackId] = 0L;
        ownerRuntime.markTop[stackId] = 0;
        ownerRuntime.openVecHdr[stackId] = -1L;
        ownerRuntime.openVecLen[stackId] = 0L;
        ownerRuntime.resets++;
    }

    public int stackId() {
        ensureOpen();
        return stackId;
    }

    public void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("GvmArena has already been closed");
        }
    }

    public long validateRef(long ref) {
        ensureOpen();
        int sid = (int) (ref >>> 56);
        if (sid != stackId) {
            throw new IllegalArgumentException(
                    "Handle belongs to stack S" + sid + ", expected GvmArena stack S" + stackId
            );
        }
        return ref;
    }

    public long usedBytes() {
        if (closed) return 0L;
        return autoManaged ? savedSp : ownerRuntime.sp[stackId];
    }

    public long peakBytes() {
        if (closed) return 0L;
        return autoManaged ? savedPeak : ownerRuntime.peak[stackId];
    }

    public long capacityBytes() {
        return closed ? 0L : capacity;
    }

    public boolean isClosed() {
        return closed;
    }

    void closeInternal() {
        if (!closed) {
            closed = true;
            if (!autoManaged) {
                ownerRuntime.detachArena(stackId);
                nativeArena.close();
            }
        }
    }

    @Override
    public void close() {
        if (pooled) {
            releasePooled(this);
            return;
        }
        closeInternal();
    }
}
