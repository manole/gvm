package gvm.runtime;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;

/**
 * Zero-GC off-heap Data Stack runtime for GVM-compiled .jless classes running on HotSpot JVM.
 *
 * Supports:
 * - Dynamic scratch stack pool: up to 32 lazily-allocated transient Data Stacks (S0..S31) per thread
 * - Dynamic first-class GvmArena slots: up to 221 simultaneously live long-lived arenas (S32..S252)
 * - Shared static read-only segment (0xFE) for interned String literals
 * - Zero Java heap allocations on all hot-path operations
 */
public final class GvmRuntime {
    public static final int NUM_SCRATCH_STACKS = 32;
    public static final int ARENA_STACK_BASE = 32;
    public static final int AUTO_STACK_ID = 252; // ephemeral mount slot for Arena.ofAuto()-backed GvmArenas
    public static final int MAX_DATA_STACKS = 253; // 0..31 scratch, 32..251 confined/pooled GvmArena, 252 auto mount, 0xFE static
    public static final int STATIC_STACK_ID = 0xFE;
    private static final int MAX_POOLED_ARENAS = 16;
    public static final long MAX_RETAINED_POOLED_BYTES = 16L * 1024L * 1024L; // evict oversized spikes on release
    public static final long DEFAULT_STACK_BYTES = 64L * 1024L * 1024L;
    private static final long OFFSET_MASK = 0x00FFFFFFFFFFFFFFL;
    private static final int MAP_HEADER_SIZE = 16;
    private static final int MAP_SLOT_SIZE = 24;

    private static final ValueLayout.OfLong LONG_LE = ValueLayout.JAVA_LONG;
    private static final ValueLayout.OfDouble DOUBLE_LE = ValueLayout.JAVA_DOUBLE;
    private static final ValueLayout.OfByte BYTE = ValueLayout.JAVA_BYTE;

    // Shared static read-only segment for interned 'static String literals
    private static final Arena STATIC_ARENA = Arena.ofShared();
    private static final MemorySegment STATIC_SEG = STATIC_ARENA.allocate(4L * 1024L * 1024L, 8);
    private static long staticSp = 0L;

    private static final ThreadLocal<GvmRuntime> THREAD_RT = ThreadLocal.withInitial(GvmRuntime::new);

    public final Arena arena;
    public final long defaultStackBytes;
    public final MemorySegment[] stacks;
    public final long[] stackCapacities;
    public final long[] sp;
    public final long[] peak;
    public final long[][] marks;
    public final int[] markTop;
    public final long[] openVecHdr;
    public final long[] openVecLen;
    private final boolean[] arenaSlotUsed;
    final GvmArena[] attachedArenas;
    private final GvmArena[] arenaPool;
    private int arenaPoolTop;
    private GvmArena[] autoBindStack;
    private int autoBindDepth;
    public long bumpAllocs;
    public long resets;

    public GvmRuntime() {
        this(DEFAULT_STACK_BYTES);
    }

    public GvmRuntime(long stackBytes) {
        this.arena = Arena.ofConfined();
        this.defaultStackBytes = stackBytes;
        this.stacks = new MemorySegment[MAX_DATA_STACKS];
        this.stackCapacities = new long[MAX_DATA_STACKS];
        this.sp = new long[MAX_DATA_STACKS];
        this.peak = new long[MAX_DATA_STACKS];
        this.marks = new long[MAX_DATA_STACKS][];
        this.markTop = new int[MAX_DATA_STACKS];
        this.openVecHdr = new long[MAX_DATA_STACKS];
        this.openVecLen = new long[MAX_DATA_STACKS];
        this.arenaSlotUsed = new boolean[MAX_DATA_STACKS];
        this.attachedArenas = new GvmArena[MAX_DATA_STACKS];
        this.arenaPool = new GvmArena[MAX_POOLED_ARENAS];
        this.arenaPoolTop = 0;
        this.autoBindStack = new GvmArena[8];
        this.autoBindDepth = 0;
        this.marks[AUTO_STACK_ID] = new long[64];
        this.openVecHdr[AUTO_STACK_ID] = -1L;
        // Pre-allocate first 4 scratch stacks for zero lazy-init cost on common hot paths
        for (int i = 0; i < 4; i++) {
            ensureScratchStack(i);
        }
    }

    private MemorySegment ensureScratchStack(int sid) {
        MemorySegment seg = stacks[sid];
        if (seg == null) {
            if (sid >= ARENA_STACK_BASE) {
                throw new IllegalStateException("GvmArena slot S" + sid + " is not attached or has been closed");
            }
            seg = arena.allocate(defaultStackBytes, 8);
            stacks[sid] = seg;
            stackCapacities[sid] = defaultStackBytes;
            marks[sid] = new long[256];
            openVecHdr[sid] = -1L;
        }
        return seg;
    }

    int attachArena(GvmArena arenaObj, MemorySegment seg, long byteSize) {
        int sid = findFreeArenaSlot();
        if (sid < 0 && arenaPoolTop > 0) {
            // Reclaim a cached pooled arena if confined slots are full
            GvmArena evicted = arenaPool[--arenaPoolTop];
            arenaPool[arenaPoolTop] = null;
            evicted.closeInternal();
            sid = findFreeArenaSlot();
        }
        if (sid < 0) {
            throw new IllegalStateException("Exceeded maximum live GvmArenas per thread (" + (AUTO_STACK_ID - ARENA_STACK_BASE) + ")");
        }
        arenaSlotUsed[sid] = true;
        attachedArenas[sid] = arenaObj;
        stacks[sid] = seg;
        stackCapacities[sid] = byteSize;
        sp[sid] = 0L;
        peak[sid] = 0L;
        if (marks[sid] == null) {
            marks[sid] = new long[64];
        }
        markTop[sid] = 0;
        openVecHdr[sid] = -1L;
        openVecLen[sid] = 0L;
        return sid;
    }

    private int findFreeArenaSlot() {
        for (int sid = ARENA_STACK_BASE; sid < AUTO_STACK_ID; sid++) {
            if (!arenaSlotUsed[sid]) {
                return sid;
            }
        }
        return -1;
    }

    void detachArena(int sid) {
        arenaSlotUsed[sid] = false;
        attachedArenas[sid] = null;
        stacks[sid] = null;
        stackCapacities[sid] = 0L;
        sp[sid] = 0L;
        peak[sid] = 0L;
        markTop[sid] = 0;
        openVecHdr[sid] = -1L;
        openVecLen[sid] = 0L;
    }

    GvmArena acquirePooledArena() {
        if (arenaPoolTop > 0) {
            GvmArena a = arenaPool[--arenaPoolTop];
            arenaPool[arenaPoolTop] = null;
            int sid = a.enterStackId();
            sp[sid] = 0L;
            markTop[sid] = 0;
            openVecHdr[sid] = -1L;
            openVecLen[sid] = 0L;
            return a;
        }
        return new GvmArena(this, GvmArena.INITIAL_POOLED_BYTES, true);
    }

    void releasePooledArena(GvmArena a) {
        int sid = a.enterStackId();
        sp[sid] = 0L;
        markTop[sid] = 0;
        openVecHdr[sid] = -1L;
        openVecLen[sid] = 0L;
        resets++;
        if (arenaPoolTop < MAX_POOLED_ARENAS && a.capacityBytes() <= MAX_RETAINED_POOLED_BYTES) {
            arenaPool[arenaPoolTop++] = a;
        } else {
            a.closeInternal();
        }
    }

    void bindAutoArena(GvmArena a) {
        GvmArena prev = attachedArenas[AUTO_STACK_ID];
        if (prev != null) {
            prev.snapshotFromRuntime(this);
            if (autoBindDepth == autoBindStack.length) {
                GvmArena[] grown = new GvmArena[autoBindStack.length * 2];
                System.arraycopy(autoBindStack, 0, grown, 0, autoBindStack.length);
                autoBindStack = grown;
            }
            autoBindStack[autoBindDepth++] = prev;
        }
        attachedArenas[AUTO_STACK_ID] = a;
        stacks[AUTO_STACK_ID] = a.segment();
        stackCapacities[AUTO_STACK_ID] = a.capacity();
        sp[AUTO_STACK_ID] = a.savedSp();
        peak[AUTO_STACK_ID] = a.savedPeak();
        markTop[AUTO_STACK_ID] = 0;
        openVecHdr[AUTO_STACK_ID] = a.savedOpenVecHdr();
        openVecLen[AUTO_STACK_ID] = a.savedOpenVecLen();
    }

    void unbindAutoArena(GvmArena a) {
        a.snapshotFromRuntime(this);
        if (autoBindDepth > 0) {
            GvmArena prev = autoBindStack[--autoBindDepth];
            autoBindStack[autoBindDepth] = null;
            attachedArenas[AUTO_STACK_ID] = prev;
            stacks[AUTO_STACK_ID] = prev.segment();
            stackCapacities[AUTO_STACK_ID] = prev.capacity();
            sp[AUTO_STACK_ID] = prev.savedSp();
            peak[AUTO_STACK_ID] = prev.savedPeak();
            markTop[AUTO_STACK_ID] = 0;
            openVecHdr[AUTO_STACK_ID] = prev.savedOpenVecHdr();
            openVecLen[AUTO_STACK_ID] = prev.savedOpenVecLen();
        } else {
            attachedArenas[AUTO_STACK_ID] = null;
            stacks[AUTO_STACK_ID] = null;
            stackCapacities[AUTO_STACK_ID] = 0L;
            sp[AUTO_STACK_ID] = 0L;
            peak[AUTO_STACK_ID] = 0L;
            markTop[AUTO_STACK_ID] = 0;
            openVecHdr[AUTO_STACK_ID] = -1L;
            openVecLen[AUTO_STACK_ID] = 0L;
        }
    }

    public static GvmRuntime current() {
        return THREAD_RT.get();
    }

    public void resetStats() {
        this.bumpAllocs = 0;
        this.resets = 0;
        for (int i = 0; i < MAX_DATA_STACKS; i++) {
            this.peak[i] = this.sp[i];
        }
    }

    public long totalPeakBytes() {
        long sum = 0;
        for (int i = 0; i < MAX_DATA_STACKS; i++) {
            sum += peak[i];
        }
        return sum;
    }

    public long totalFinalBytes() {
        long sum = 0;
        for (int i = 0; i < MAX_DATA_STACKS; i++) {
            sum += sp[i];
        }
        return sum;
    }

    public static synchronized long internStaticString(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        long aligned = (8L + bytes.length + 7L) & ~7L;
        if (staticSp + aligned > STATIC_SEG.byteSize()) {
            throw new RuntimeException("GVM static string segment overflow");
        }
        long off = staticSp;
        staticSp += aligned;
        STATIC_SEG.set(LONG_LE, off, bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            STATIC_SEG.set(BYTE, off + 8L + i, bytes[i]);
        }
        return ((long) STATIC_STACK_ID << 56) | off;
    }

    private static long bump(int sid, long nbytes, GvmRuntime rt) {
        if (rt.stacks[sid] == null) {
            rt.ensureScratchStack(sid);
        }
        long aligned = (nbytes + 7L) & ~7L;
        long off = rt.sp[sid];
        long next = off + aligned;
        if (next > rt.stackCapacities[sid]) {
            GvmArena arenaObj = rt.attachedArenas[sid];
            if (arenaObj != null) {
                arenaObj.grow(next, rt);
            } else {
                throw new RuntimeException("DataStack S" + sid + " overflow (" + next + " > " + rt.stackCapacities[sid] + ")");
            }
        }
        rt.sp[sid] = next;
        if (next > rt.peak[sid]) {
            rt.peak[sid] = next;
        }
        rt.bumpAllocs++;
        return off;
    }

    // -----------------------------------------------------------------------
    // Regions: MARK / RESET
    // -----------------------------------------------------------------------

    public static void mark(int sid, GvmRuntime rt) {
        if (rt.stacks[sid] == null) {
            rt.ensureScratchStack(sid);
        }
        int top = rt.markTop[sid];
        long[] m = rt.marks[sid];
        if (top == m.length) {
            long[] grown = new long[m.length * 2];
            System.arraycopy(m, 0, grown, 0, m.length);
            rt.marks[sid] = m = grown;
        }
        m[top] = rt.sp[sid];
        rt.markTop[sid] = top + 1;
    }

    public static void reset(int sid, GvmRuntime rt) {
        int top = rt.markTop[sid] - 1;
        rt.markTop[sid] = top;
        rt.sp[sid] = rt.marks[sid][top];
        rt.resets++;
    }

    // -----------------------------------------------------------------------
    // Inline Structs
    // -----------------------------------------------------------------------

    public static long allocStruct(int sid, int byteSize, GvmRuntime rt) {
        long aligned = (byteSize + 7L) & ~7L;
        long off = bump(sid, aligned, rt);
        MemorySegment seg = rt.stacks[sid];
        for (long p = 0; p < aligned; p += 8L) {
            seg.set(LONG_LE, off + p, 0L);
        }
        return ((long) sid << 56) | off;
    }

    public static MemorySegment stackSeg(int sid, GvmRuntime rt) {
        MemorySegment seg = rt.stacks[sid];
        if (seg == null) {
            seg = rt.ensureScratchStack(sid);
        }
        return seg;
    }

    public static long getFieldSeg(long ref, int byteOff, MemorySegment seg) {
        return seg.get(LONG_LE, (ref & OFFSET_MASK) + byteOff);
    }

    public static void setFieldSeg(long ref, long val, int byteOff, MemorySegment seg) {
        seg.set(LONG_LE, (ref & OFFSET_MASK) + byteOff, val);
    }

    public static double getFieldF64Seg(long ref, int byteOff, MemorySegment seg) {
        return seg.get(DOUBLE_LE, (ref & OFFSET_MASK) + byteOff);
    }

    public static void setFieldF64Seg(long ref, double val, int byteOff, MemorySegment seg) {
        seg.set(DOUBLE_LE, (ref & OFFSET_MASK) + byteOff, val);
    }

    public static long getField(long ref, int byteOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = (ref & OFFSET_MASK) + byteOff;
        return rt.stacks[sid].get(LONG_LE, off);
    }

    public static void setField(long ref, long val, int byteOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = (ref & OFFSET_MASK) + byteOff;
        rt.stacks[sid].set(LONG_LE, off, val);
    }

    public static double getFieldF64(long ref, int byteOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = (ref & OFFSET_MASK) + byteOff;
        return rt.stacks[sid].get(DOUBLE_LE, off);
    }

    public static void setFieldF64(long ref, double val, int byteOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = (ref & OFFSET_MASK) + byteOff;
        rt.stacks[sid].set(DOUBLE_LE, off, val);
    }

    public static void copyStruct(long dstRef, long srcRef, int byteSize, GvmRuntime rt) {
        int dstSid = (int) (dstRef >>> 56);
        long dstOff = dstRef & OFFSET_MASK;
        int srcSid = (int) (srcRef >>> 56);
        long srcOff = srcRef & OFFSET_MASK;
        MemorySegment srcSeg = rt.stacks[srcSid];
        MemorySegment dstSeg = rt.stacks[dstSid];
        if (byteSize <= 64) {
            for (long p = 0; p < byteSize; p += 8L) {
                dstSeg.set(LONG_LE, dstOff + p, srcSeg.get(LONG_LE, srcOff + p));
            }
        } else {
            MemorySegment.copy(srcSeg, srcOff, dstSeg, dstOff, byteSize);
        }
    }

    // -----------------------------------------------------------------------
    // Live Open Vectors (ArrayList<T>) + Arena Tip Resumption
    // -----------------------------------------------------------------------

    public static long vecOpen(int sid, GvmRuntime rt) {
        long hdrOff = bump(sid, 8L, rt);
        rt.stacks[sid].set(LONG_LE, hdrOff, 0L);
        rt.openVecHdr[sid] = hdrOff;
        rt.openVecLen[sid] = 0L;
        return ((long) sid << 56) | hdrOff;
    }

    public static void vecResume(long vecRef, int sid, int elemSize, GvmRuntime rt) {
        int refSid = (int) (vecRef >>> 56);
        if (refSid != sid) {
            throw new IllegalStateException("Cannot resume ArrayList: handle stack S" + refSid + " != S" + sid);
        }
        long hdrOff = vecRef & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long len = seg.get(LONG_LE, hdrOff);
        long expectedTip = hdrOff + 8L + len * elemSize;
        if (rt.sp[sid] != expectedTip) {
            throw new IllegalStateException(
                    "Cannot append to ArrayList on S" + sid + ": container is no longer at active DataStack tip"
            );
        }
        rt.openVecHdr[sid] = hdrOff;
        rt.openVecLen[sid] = len;
    }

    public static void vecPushI64(long val, int sid, GvmRuntime rt) {
        long off = bump(sid, 8L, rt);
        MemorySegment seg = rt.stacks[sid];
        seg.set(LONG_LE, off, val);
        long newLen = rt.openVecLen[sid] + 1L;
        rt.openVecLen[sid] = newLen;
        seg.set(LONG_LE, rt.openVecHdr[sid], newLen);
    }

    public static void vecPushF64(double val, int sid, GvmRuntime rt) {
        long off = bump(sid, 8L, rt);
        MemorySegment seg = rt.stacks[sid];
        seg.set(DOUBLE_LE, off, val);
        long newLen = rt.openVecLen[sid] + 1L;
        rt.openVecLen[sid] = newLen;
        seg.set(LONG_LE, rt.openVecHdr[sid], newLen);
    }

    public static void vecPushStruct(long srcRef, int sid, int byteSize, GvmRuntime rt) {
        int srcSid = (int) (srcRef >>> 56);
        long srcOff = srcRef & OFFSET_MASK;
        long dstOff = bump(sid, byteSize, rt);
        MemorySegment srcSeg = rt.stacks[srcSid];
        MemorySegment dstSeg = rt.stacks[sid];
        if (byteSize <= 64) {
            for (long p = 0; p < byteSize; p += 8L) {
                dstSeg.set(LONG_LE, dstOff + p, srcSeg.get(LONG_LE, srcOff + p));
            }
        } else {
            MemorySegment.copy(srcSeg, srcOff, dstSeg, dstOff, byteSize);
        }
        long newLen = rt.openVecLen[sid] + 1L;
        rt.openVecLen[sid] = newLen;
        dstSeg.set(LONG_LE, rt.openVecHdr[sid], newLen);
    }

    public static long vecEmplaceStruct(int sid, int byteSize, GvmRuntime rt) {
        long dstOff = bump(sid, byteSize, rt);
        MemorySegment dstSeg = rt.stacks[sid];
        long newLen = rt.openVecLen[sid] + 1L;
        rt.openVecLen[sid] = newLen;
        dstSeg.set(LONG_LE, rt.openVecHdr[sid], newLen);
        return ((long) sid << 56) | dstOff;
    }

    public static void vecClose(int sid, GvmRuntime rt) {
        rt.openVecHdr[sid] = -1L;
        rt.openVecLen[sid] = 0L;
    }

    public static long vecLen(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        return rt.stacks[sid].get(LONG_LE, off);
    }

    public static long vecGetI64(long ref, long idx, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        return seg.get(LONG_LE, off + 8L + (idx << 3));
    }

    public static void vecSetI64(long ref, long idx, long val, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        seg.set(LONG_LE, off + 8L + (idx << 3), val);
    }

    public static double vecGetF64(long ref, long idx, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        return seg.get(DOUBLE_LE, off + 8L + (idx << 3));
    }

    public static void vecSetF64(long ref, long idx, double val, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        seg.set(DOUBLE_LE, off + 8L + (idx << 3), val);
    }

    public static long vecGetElemRef(long ref, long idx, int elemSize, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        long len = rt.stacks[sid].get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        return ((long) sid << 56) | (off + 8L + idx * elemSize);
    }

    public static long vecGetStructField(long ref, long idx, int elemSize, int fieldOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        return seg.get(LONG_LE, off + 8L + idx * elemSize + fieldOff);
    }

    public static long vecLenSeg(long ref, MemorySegment seg) {
        return seg.get(LONG_LE, ref & OFFSET_MASK);
    }

    public static long vecGetI64Seg(long ref, long idx, MemorySegment seg) {
        long off = ref & OFFSET_MASK;
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        return seg.get(LONG_LE, off + 8L + (idx << 3));
    }

    public static void vecSetI64Seg(long ref, long idx, long val, MemorySegment seg) {
        long off = ref & OFFSET_MASK;
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        seg.set(LONG_LE, off + 8L + (idx << 3), val);
    }

    public static double vecGetF64Seg(long ref, long idx, MemorySegment seg) {
        long off = ref & OFFSET_MASK;
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        return seg.get(DOUBLE_LE, off + 8L + (idx << 3));
    }

    public static void vecSetF64Seg(long ref, long idx, double val, MemorySegment seg) {
        long off = ref & OFFSET_MASK;
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        seg.set(DOUBLE_LE, off + 8L + (idx << 3), val);
    }

    public static long vecGetElemRefSeg(long ref, long idx, int elemSize, MemorySegment seg) {
        long off = ref & OFFSET_MASK;
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        return (ref & ~OFFSET_MASK) | (off + 8L + idx * elemSize);
    }

    public static long vecGetStructFieldSeg(long ref, long idx, int elemSize, int fieldOff, MemorySegment seg) {
        long off = ref & OFFSET_MASK;
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        return seg.get(LONG_LE, off + 8L + idx * elemSize + fieldOff);
    }

    public static double vecGetStructFieldF64Seg(long ref, long idx, int elemSize, int fieldOff, MemorySegment seg) {
        long off = ref & OFFSET_MASK;
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        return seg.get(DOUBLE_LE, off + 8L + idx * elemSize + fieldOff);
    }

    public static void vecSetStructFieldSeg(long ref, long idx, long val, int elemSize, int fieldOff, MemorySegment seg) {
        long off = ref & OFFSET_MASK;
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        seg.set(LONG_LE, off + 8L + idx * elemSize + fieldOff, val);
    }

    public static void vecSetStructFieldF64Seg(long ref, long idx, double val, int elemSize, int fieldOff, MemorySegment seg) {
        long off = ref & OFFSET_MASK;
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        seg.set(DOUBLE_LE, off + 8L + idx * elemSize + fieldOff, val);
    }

    public static double vecGetStructFieldF64(long ref, long idx, int elemSize, int fieldOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long len = seg.get(LONG_LE, off);
        if (Long.compareUnsigned(idx, len) >= 0) {
            throw new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
        }
        return seg.get(DOUBLE_LE, off + 8L + idx * elemSize + fieldOff);
    }

    // -----------------------------------------------------------------------
    // Inline Strings
    // -----------------------------------------------------------------------

    private static MemorySegment strSeg(int sid, GvmRuntime rt) {
        return sid == STATIC_STACK_ID ? STATIC_SEG : rt.stacks[sid];
    }

    public static long strConcat(long aRef, long bRef, int sid, GvmRuntime rt) {
        int aSid = (int) (aRef >>> 56);
        long aOff = aRef & OFFSET_MASK;
        int bSid = (int) (bRef >>> 56);
        long bOff = bRef & OFFSET_MASK;
        MemorySegment aSeg = strSeg(aSid, rt);
        MemorySegment bSeg = strSeg(bSid, rt);
        long aLen = aSeg.get(LONG_LE, aOff);
        long bLen = bSeg.get(LONG_LE, bOff);
        long total = aLen + bLen;
        long dstOff = bump(sid, 8L + total, rt);
        // Re-fetch segments after bump() in case arena backing segment grew
        aSeg = strSeg(aSid, rt);
        bSeg = strSeg(bSid, rt);
        MemorySegment dstSeg = rt.stacks[sid];
        dstSeg.set(LONG_LE, dstOff, total);
        if (aLen > 0) {
            MemorySegment.copy(aSeg, aOff + 8L, dstSeg, dstOff + 8L, aLen);
        }
        if (bLen > 0) {
            MemorySegment.copy(bSeg, bOff + 8L, dstSeg, dstOff + 8L + aLen, bLen);
        }
        return ((long) sid << 56) | dstOff;
    }

    public static long strLen(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        return strSeg(sid, rt).get(LONG_LE, off);
    }

    public static long strEq(long aRef, long bRef, GvmRuntime rt) {
        int aSid = (int) (aRef >>> 56);
        long aOff = aRef & OFFSET_MASK;
        int bSid = (int) (bRef >>> 56);
        long bOff = bRef & OFFSET_MASK;
        MemorySegment aSeg = strSeg(aSid, rt);
        MemorySegment bSeg = strSeg(bSid, rt);
        long aLen = aSeg.get(LONG_LE, aOff);
        long bLen = bSeg.get(LONG_LE, bOff);
        if (aLen != bLen) {
            return 0L;
        }
        for (long i = 0; i < aLen; i++) {
            if (aSeg.get(BYTE, aOff + 8L + i) != bSeg.get(BYTE, bOff + 8L + i)) {
                return 0L;
            }
        }
        return 1L;
    }

    // -----------------------------------------------------------------------
    // Flat Inline HashMap<Long, Long>
    // -----------------------------------------------------------------------

    private static long mapHash(long key, long cap) {
        return (key * -7046029254386353131L) & (cap - 1L);
    }

    public static long mapNew(int sid, int requestedCap, GvmRuntime rt) {
        long cap = 16L;
        while (cap < requestedCap) {
            cap <<= 1;
        }
        long totalBytes = MAP_HEADER_SIZE + cap * MAP_SLOT_SIZE;
        long off = bump(sid, totalBytes, rt);
        MemorySegment seg = rt.stacks[sid];
        for (long p = 0; p < totalBytes; p += 8L) {
            seg.set(LONG_LE, off + p, 0L);
        }
        seg.set(LONG_LE, off, cap);
        seg.set(LONG_LE, off + 8L, 0L);
        return ((long) sid << 56) | off;
    }

    public static void mapSet(long mapRef, long key, long val, GvmRuntime rt) {
        int sid = (int) (mapRef >>> 56);
        long off = mapRef & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long cap = seg.get(LONG_LE, off);
        long count = seg.get(LONG_LE, off + 8L);
        long idx = mapHash(key, cap);
        long firstTomb = -1L;
        for (long i = 0; i < cap; i++) {
            long slotOff = off + MAP_HEADER_SIZE + idx * MAP_SLOT_SIZE;
            long state = seg.get(LONG_LE, slotOff);
            if (state == 0L) {
                long target = firstTomb >= 0L ? firstTomb : slotOff;
                seg.set(LONG_LE, target, 1L);
                seg.set(LONG_LE, target + 8L, key);
                seg.set(LONG_LE, target + 16L, val);
                seg.set(LONG_LE, off + 8L, count + 1L);
                return;
            }
            if (state == 1L && seg.get(LONG_LE, slotOff + 8L) == key) {
                seg.set(LONG_LE, slotOff + 16L, val);
                return;
            }
            if (state == 2L && firstTomb < 0L) {
                firstTomb = slotOff;
            }
            idx = (idx + 1L) & (cap - 1L);
        }
        if (firstTomb >= 0L) {
            seg.set(LONG_LE, firstTomb, 1L);
            seg.set(LONG_LE, firstTomb + 8L, key);
            seg.set(LONG_LE, firstTomb + 16L, val);
            seg.set(LONG_LE, off + 8L, count + 1L);
            return;
        }
        throw new RuntimeException("Inline DataStack HashMap full (capacity=" + cap + ")");
    }

    public static long mapGet(long mapRef, long key, GvmRuntime rt) {
        int sid = (int) (mapRef >>> 56);
        long off = mapRef & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long cap = seg.get(LONG_LE, off);
        long idx = mapHash(key, cap);
        for (long i = 0; i < cap; i++) {
            long slotOff = off + MAP_HEADER_SIZE + idx * MAP_SLOT_SIZE;
            long state = seg.get(LONG_LE, slotOff);
            if (state == 0L) {
                return 0L;
            }
            if (state == 1L && seg.get(LONG_LE, slotOff + 8L) == key) {
                return seg.get(LONG_LE, slotOff + 16L);
            }
            idx = (idx + 1L) & (cap - 1L);
        }
        return 0L;
    }

    public static long mapLen(long mapRef, GvmRuntime rt) {
        int sid = (int) (mapRef >>> 56);
        long off = mapRef & OFFSET_MASK;
        return rt.stacks[sid].get(LONG_LE, off + 8L);
    }

    public static void mapDelete(long mapRef, long key, GvmRuntime rt) {
        int sid = (int) (mapRef >>> 56);
        long off = mapRef & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long cap = seg.get(LONG_LE, off);
        long count = seg.get(LONG_LE, off + 8L);
        long idx = mapHash(key, cap);
        for (long i = 0; i < cap; i++) {
            long slotOff = off + MAP_HEADER_SIZE + idx * MAP_SLOT_SIZE;
            long state = seg.get(LONG_LE, slotOff);
            if (state == 0L) {
                return;
            }
            if (state == 1L && seg.get(LONG_LE, slotOff + 8L) == key) {
                seg.set(LONG_LE, slotOff, 2L);
                seg.set(LONG_LE, off + 8L, count - 1L);
                return;
            }
            idx = (idx + 1L) & (cap - 1L);
        }
    }

    // -----------------------------------------------------------------------
    // Closed Interfaces (Inline Tagged Unions)
    // -----------------------------------------------------------------------

    public static long unionPack(long srcRef, int sid, int unionSize, int tag, int srcSize, GvmRuntime rt) {
        int srcSid = (int) (srcRef >>> 56);
        long srcOff = srcRef & OFFSET_MASK;
        long dstOff = bump(sid, unionSize, rt);
        MemorySegment dstSeg = rt.stacks[sid];
        for (long p = 0; p < unionSize; p += 8L) {
            dstSeg.set(LONG_LE, dstOff + p, 0L);
        }
        dstSeg.set(LONG_LE, dstOff, tag);
        MemorySegment.copy(rt.stacks[srcSid], srcOff, dstSeg, dstOff + 8L, srcSize);
        return ((long) sid << 56) | dstOff;
    }

    public static long unionTag(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        return rt.stacks[sid].get(LONG_LE, off);
    }

    // -----------------------------------------------------------------------
    // Diagnostics / Printing
    // -----------------------------------------------------------------------

    public static String formatManaged(GvmArena arena, String className) {
        String mode = arena.isAutoManaged() ? "auto" : (arena.isPooled() ? "pooled" : "confined");
        return className + "[offHeap=" + arena.usedBytes() + "B, mode=" + mode + "]";
    }

    public static void printI64(long val, GvmRuntime rt) {
        System.out.println(val);
    }

    public static void printF64(double val, GvmRuntime rt) {
        if (val == (long) val) {
            System.out.println((long) val);
        } else {
            System.out.println(val);
        }
    }

    public static void printBool(long val, GvmRuntime rt) {
        System.out.println(val != 0L);
    }

    public static void printStr(long ref, GvmRuntime rt) {
        System.out.println(copyStrToJava(ref, rt));
    }

    public static void printVecI64(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        long len = seg.get(LONG_LE, off);
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (long i = 0; i < len; i++) {
            if (i > 0) sb.append(", ");
            sb.append(seg.get(LONG_LE, off + 8L + (i << 3)));
        }
        sb.append(']');
        System.out.println(sb.toString());
    }

    // -----------------------------------------------------------------------
    // Interop Marshaling Helpers (GC Java <-> Zero-GC GVM Boundary)
    // -----------------------------------------------------------------------

    public static long copyLongArrayToStack(long[] arr, int sid, GvmRuntime rt) {
        long off = bump(sid, 8L + ((long) arr.length << 3), rt);
        MemorySegment seg = rt.stacks[sid];
        seg.set(LONG_LE, off, arr.length);
        for (int i = 0; i < arr.length; i++) {
            seg.set(LONG_LE, off + 8L + ((long) i << 3), arr[i]);
        }
        return ((long) sid << 56) | off;
    }

    public static long[] copyVecI64ToJava(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        MemorySegment seg = rt.stacks[sid];
        int len = (int) seg.get(LONG_LE, off);
        long[] out = new long[len];
        for (int i = 0; i < len; i++) {
            out[i] = seg.get(LONG_LE, off + 8L + ((long) i << 3));
        }
        return out;
    }

    public static long copyStrToStack(String s, int sid, GvmRuntime rt) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        long off = bump(sid, 8L + bytes.length, rt);
        MemorySegment seg = rt.stacks[sid];
        seg.set(LONG_LE, off, bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            seg.set(BYTE, off + 8L + i, bytes[i]);
        }
        return ((long) sid << 56) | off;
    }

    public static String copyStrToJava(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        long off = ref & OFFSET_MASK;
        MemorySegment seg = strSeg(sid, rt);
        int len = (int) seg.get(LONG_LE, off);
        byte[] bytes = new byte[len];
        for (int i = 0; i < len; i++) {
            bytes[i] = seg.get(BYTE, off + 8L + i);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
