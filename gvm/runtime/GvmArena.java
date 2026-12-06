package gvm.runtime;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;

/**
 * First-class long-lived zero-GC off-heap arena implementing AutoCloseable.
 *
 * Allows regular Java code to allocate, mutate, and query zero-GC .jless data structures
 * (such as RBTree or HashMap) across arbitrary method calls, then free the entire arena in O(1)
 * via try-with-resources with 0 B JVM heap allocation and 0 GC pauses.
 *
 * Enforces runtime safety at the GC <-> .jless boundary:
 * - Use-after-close throws IllegalStateException
 * - Passing a handle belonging to a different arena throws IllegalArgumentException
 */
public final class GvmArena implements AutoCloseable {
    private final GvmRuntime ownerRuntime;
    private final Arena nativeArena;
    private final MemorySegment segment;
    private final int stackId;
    private boolean closed;

    private GvmArena(GvmRuntime rt, long byteSize) {
        this.ownerRuntime = rt;
        this.nativeArena = Arena.ofConfined();
        this.segment = nativeArena.allocate(byteSize, 8);
        this.stackId = rt.attachArena(segment, byteSize);
        this.closed = false;
    }

    public static final long DEFAULT_ARENA_BYTES = 4L * 1024L * 1024L;

    public static GvmArena open() {
        return open(DEFAULT_ARENA_BYTES);
    }

    public static GvmArena open(long byteSize) {
        return new GvmArena(GvmRuntime.current(), byteSize);
    }

    public GvmRuntime runtime() {
        return ownerRuntime;
    }

    public void reset() {
        ensureOpen();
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
        return closed ? 0L : ownerRuntime.sp[stackId];
    }

    public long peakBytes() {
        return closed ? 0L : ownerRuntime.peak[stackId];
    }

    public boolean isClosed() {
        return closed;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            ownerRuntime.detachArena(stackId);
            nativeArena.close();
        }
    }
}
