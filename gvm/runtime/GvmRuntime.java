package gvm.runtime;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Zero-GC off-heap Data Stack runtime for GVM-compiled .jless classes running on HotSpot JVM.
 *
 * Uses native-order DirectByteBuffers (`ByteBuffer.allocateDirect`) so HotSpot C2 compiles
 * off-heap loads/stores directly to raw native memory instructions with int range-check elimination
 * (~15 IR nodes/access vs ~250 IR nodes/access for ScopedMemoryAccess), while keeping 100% of
 * data off the JVM GC heap (0 B heap allocation, 0 GC scanning).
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
    public static final int AUTO_STACK_ID = 252; // ephemeral mount slot for auto-managed GvmArenas
    public static final int MAX_DATA_STACKS = 253; // 0..31 scratch, 32..251 confined/pooled GvmArena, 252 auto mount, 0xFE static
    public static final int STATIC_STACK_ID = 0xFE;
    private static final int MAX_POOLED_ARENAS = 16;
    public static final long MAX_RETAINED_POOLED_BYTES = 16L * 1024L * 1024L; // evict oversized spikes on release
    public static final long DEFAULT_STACK_BYTES = 8L * 1024L * 1024L;
    private static final long OFFSET_MASK = 0x00FFFFFFFFFFFFFFL;
    private static final int MAP_HEADER_SIZE = 16;
    private static final int MAP_SLOT_SIZE = 24;

    // Shared static read-only off-heap buffer for interned 'static String literals
    private static final ByteBuffer STATIC_SEG = ByteBuffer.allocateDirect(1024 * 1024).order(ByteOrder.nativeOrder());
    private static long staticSp = 0L;

    private static final ThreadLocal<GvmRuntime> THREAD_RT = ThreadLocal.withInitial(GvmRuntime::new);

    public final long defaultStackBytes;
    public final ByteBuffer[] stacks;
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
    private long retiredPeakBytes;

    public GvmRuntime() {
        this(DEFAULT_STACK_BYTES);
    }

    public GvmRuntime(long stackBytes) {
        this.defaultStackBytes = stackBytes;
        this.stacks = new ByteBuffer[MAX_DATA_STACKS];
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
        // Pre-allocate first 2 scratch stacks for zero lazy-init cost on common hot paths
        for (int i = 0; i < 2; i++) {
            ensureScratchStack(i);
        }
    }

    private ByteBuffer ensureScratchStack(int sid) {
        ByteBuffer seg = stacks[sid];
        if (seg == null) {
            if (sid >= ARENA_STACK_BASE) {
                throw new IllegalStateException("GvmArena slot S" + sid + " is not attached or has been closed");
            }
            seg = ByteBuffer.allocateDirect((int) defaultStackBytes).order(ByteOrder.nativeOrder());
            stacks[sid] = seg;
            stackCapacities[sid] = defaultStackBytes;
            marks[sid] = new long[256];
            openVecHdr[sid] = -1L;
        }
        return seg;
    }

    int attachArena(GvmArena arenaObj, ByteBuffer seg, long byteSize) {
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
        long p = Math.max(peak[sid], sp[sid]);
        if (p > retiredPeakBytes) {
            retiredPeakBytes = p;
        }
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
        if (sp[sid] > peak[sid]) {
            peak[sid] = sp[sid];
        }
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
        openVecHdr[AUTO_STACK_ID] = -1L;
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
            openVecHdr[AUTO_STACK_ID] = -1L;
        } else {
            attachedArenas[AUTO_STACK_ID] = null;
            stacks[AUTO_STACK_ID] = null;
            stackCapacities[AUTO_STACK_ID] = 0L;
            sp[AUTO_STACK_ID] = 0L;
            peak[AUTO_STACK_ID] = 0L;
            if (openVecHdr[AUTO_STACK_ID] != -1L) {
                openVecHdr[AUTO_STACK_ID] = -1L;
                openVecLen[AUTO_STACK_ID] = 0L;
            }
        }
    }

    public static GvmRuntime current() {
        return THREAD_RT.get();
    }

    public void resetStats() {
        this.bumpAllocs = 0;
        this.resets = 0;
        this.retiredPeakBytes = 0;
        for (int i = 0; i < MAX_DATA_STACKS; i++) {
            this.peak[i] = this.sp[i];
        }
    }

    public long totalPeakBytes() {
        long sum = 0;
        for (int i = 0; i < MAX_DATA_STACKS; i++) {
            sum += Math.max(peak[i], sp[i]);
        }
        return Math.max(sum, retiredPeakBytes);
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
        if (staticSp + aligned > STATIC_SEG.capacity()) {
            throw new RuntimeException("GVM static string segment overflow");
        }
        int off = (int) staticSp;
        staticSp += aligned;
        STATIC_SEG.putLong(off, bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            STATIC_SEG.put(off + 8 + i, bytes[i]);
        }
        return ((long) STATIC_STACK_ID << 56) | (off & 0xFFFFFFFFL);
    }

    private static long bump(int sid, long nbytes, GvmRuntime rt) {
        long aligned = (nbytes + 7L) & ~7L;
        long off = rt.sp[sid];
        long next = off + aligned;
        if (next > rt.stackCapacities[sid]) {
            return bumpSlow(sid, off, next, rt);
        }
        rt.sp[sid] = next;
        return off;
    }

    private static long bumpAligned(int sid, long aligned, GvmRuntime rt) {
        long off = rt.sp[sid];
        long next = off + aligned;
        if (next > rt.stackCapacities[sid]) {
            return bumpSlow(sid, off, next, rt);
        }
        rt.sp[sid] = next;
        return off;
    }

    private static long bumpSlow(int sid, long off, long next, GvmRuntime rt) {
        if (rt.stacks[sid] == null) {
            rt.ensureScratchStack(sid);
        }
        if (next > rt.stackCapacities[sid]) {
            GvmArena arenaObj = rt.attachedArenas[sid];
            if (arenaObj != null) {
                arenaObj.grow(next, rt);
            } else {
                throw new RuntimeException("DataStack S" + sid + " overflow (" + next + " > " + rt.stackCapacities[sid] + ")");
            }
        }
        rt.sp[sid] = next;
        return off;
    }

    private static IndexOutOfBoundsException oob(long idx, long len) {
        return new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
    }

    private static IndexOutOfBoundsException oobInt(int idx, int len) {
        return new IndexOutOfBoundsException("Index " + idx + " out of bounds for length " + len);
    }

    /**
     * Exact 64-bit remainder with a fast bitmask path for positive power-of-2 divisors.
     * Replaces ~40-cycle hardware ldiv with a 2-cycle bitwise AND on hash tables / ring buffers.
     */
    public static long remI64(long a, long b) {
        if (a >= 0L && b > 0L && (b & (b - 1L)) == 0L) {
            return a & (b - 1L);
        }
        return a % b;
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
        long cur = rt.sp[sid];
        if (cur > rt.peak[sid]) {
            rt.peak[sid] = cur;
        }
        int top = rt.markTop[sid] - 1;
        rt.markTop[sid] = top;
        rt.sp[sid] = rt.marks[sid][top];
        rt.resets++;
    }

    public static void resetTo(int sid, long savedSp, GvmRuntime rt) {
        long cur = rt.sp[sid];
        if (cur > rt.peak[sid]) {
            rt.peak[sid] = cur;
        }
        rt.sp[sid] = savedSp;
        rt.resets++;
    }

    // -----------------------------------------------------------------------
    // Inline Structs
    // -----------------------------------------------------------------------

    public static long allocStruct(int sid, int byteSize, GvmRuntime rt) {
        int aligned = (byteSize + 7) & ~7;
        int off = (int) bumpAligned(sid, aligned, rt);
        ByteBuffer seg = rt.stacks[sid];
        for (int p = 0; p < aligned; p += 8) {
            seg.putLong(off + p, 0L);
        }
        return ((long) sid << 56) | (off & 0xFFFFFFFFL);
    }

    public static long allocStructRaw(int sid, int byteSize, GvmRuntime rt) {
        int aligned = (byteSize + 7) & ~7;
        int off = (int) bumpAligned(sid, aligned, rt);
        return ((long) sid << 56) | (off & 0xFFFFFFFFL);
    }

    public static ByteBuffer stackSeg(int sid, GvmRuntime rt) {
        ByteBuffer seg = rt.stacks[sid];
        if (seg == null) {
            seg = rt.ensureScratchStack(sid);
        }
        return seg;
    }

    public static long getFieldSeg(long ref, int byteOff, ByteBuffer seg) {
        return seg.getLong((int) ref + byteOff);
    }

    public static void setFieldSeg(long ref, long val, int byteOff, ByteBuffer seg) {
        seg.putLong((int) ref + byteOff, val);
    }

    public static double getFieldF64Seg(long ref, int byteOff, ByteBuffer seg) {
        return seg.getDouble((int) ref + byteOff);
    }

    public static void setFieldF64Seg(long ref, double val, int byteOff, ByteBuffer seg) {
        seg.putDouble((int) ref + byteOff, val);
    }

    public static long getField(long ref, int byteOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        return rt.stacks[sid].getLong((int) ref + byteOff);
    }

    public static void setField(long ref, long val, int byteOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        rt.stacks[sid].putLong((int) ref + byteOff, val);
    }

    public static double getFieldF64(long ref, int byteOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        return rt.stacks[sid].getDouble((int) ref + byteOff);
    }

    public static void setFieldF64(long ref, double val, int byteOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        rt.stacks[sid].putDouble((int) ref + byteOff, val);
    }

    public static void copyStruct(long dstRef, long srcRef, int byteSize, GvmRuntime rt) {
        int dstSid = (int) (dstRef >>> 56);
        int dstOff = (int) dstRef;
        int srcSid = (int) (srcRef >>> 56);
        int srcOff = (int) srcRef;
        ByteBuffer srcSeg = rt.stacks[srcSid];
        ByteBuffer dstSeg = rt.stacks[dstSid];
        if (byteSize <= 64) {
            for (int p = 0; p < byteSize; p += 8) {
                dstSeg.putLong(dstOff + p, srcSeg.getLong(srcOff + p));
            }
        } else {
            dstSeg.put(dstOff, srcSeg, srcOff, byteSize);
        }
    }

    // -----------------------------------------------------------------------
    // Live Open Vectors (ArrayList<T>) + Arena Tip Resumption
    // -----------------------------------------------------------------------

    public static long vecOpen(int sid, GvmRuntime rt) {
        long hdrOff = bumpAligned(sid, 8L, rt);
        rt.stacks[sid].putLong((int) hdrOff, 0L);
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
        ByteBuffer seg = rt.stacks[sid];
        long len = seg.getLong((int) hdrOff);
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
        int off = (int) bumpAligned(sid, 8L, rt);
        ByteBuffer seg = rt.stacks[sid];
        seg.putLong(off, val);
        long newLen = rt.openVecLen[sid] + 1L;
        rt.openVecLen[sid] = newLen;
        seg.putLong((int) rt.openVecHdr[sid], newLen);
    }

    public static void vecPushF64(double val, int sid, GvmRuntime rt) {
        int off = (int) bumpAligned(sid, 8L, rt);
        ByteBuffer seg = rt.stacks[sid];
        seg.putDouble(off, val);
        long newLen = rt.openVecLen[sid] + 1L;
        rt.openVecLen[sid] = newLen;
        seg.putLong((int) rt.openVecHdr[sid], newLen);
    }

    public static void vecPushStruct(long srcRef, int sid, int byteSize, GvmRuntime rt) {
        int srcSid = (int) (srcRef >>> 56);
        int srcOff = (int) srcRef;
        int dstOff = (int) bump(sid, byteSize, rt);
        ByteBuffer srcSeg = rt.stacks[srcSid];
        ByteBuffer dstSeg = rt.stacks[sid];
        if (byteSize <= 64) {
            for (int p = 0; p < byteSize; p += 8) {
                dstSeg.putLong(dstOff + p, srcSeg.getLong(srcOff + p));
            }
        } else {
            dstSeg.put(dstOff, srcSeg, srcOff, byteSize);
        }
        long newLen = rt.openVecLen[sid] + 1L;
        rt.openVecLen[sid] = newLen;
        dstSeg.putLong((int) rt.openVecHdr[sid], newLen);
    }

    public static void vecPushI64NoFlush(long val, int sid, GvmRuntime rt) {
        int off = (int) bumpAligned(sid, 8L, rt);
        rt.stacks[sid].putLong(off, val);
        rt.openVecLen[sid]++;
    }

    public static void vecPushF64NoFlush(double val, int sid, GvmRuntime rt) {
        int off = (int) bumpAligned(sid, 8L, rt);
        rt.stacks[sid].putDouble(off, val);
        rt.openVecLen[sid]++;
    }

    public static long vecEmplaceStruct(int sid, int byteSize, GvmRuntime rt) {
        long dstOff = bumpAligned(sid, byteSize, rt);
        ByteBuffer dstSeg = rt.stacks[sid];
        long newLen = rt.openVecLen[sid] + 1L;
        rt.openVecLen[sid] = newLen;
        dstSeg.putLong((int) rt.openVecHdr[sid], newLen);
        return ((long) sid << 56) | dstOff;
    }

    public static long vecEmplaceStructNoFlush(int sid, int byteSize, GvmRuntime rt) {
        long dstOff = bumpAligned(sid, byteSize, rt);
        rt.openVecLen[sid]++;
        return ((long) sid << 56) | dstOff;
    }

    public static void vecPushStructNoFlush(long srcRef, int sid, int byteSize, GvmRuntime rt) {
        int srcSid = (int) (srcRef >>> 56);
        int srcOff = (int) srcRef;
        int dstOff = (int) bump(sid, byteSize, rt);
        ByteBuffer srcSeg = rt.stacks[srcSid];
        ByteBuffer dstSeg = rt.stacks[sid];
        if (byteSize <= 64) {
            for (int p = 0; p < byteSize; p += 8) {
                dstSeg.putLong(dstOff + p, srcSeg.getLong(srcOff + p));
            }
        } else {
            dstSeg.put(dstOff, srcSeg, srcOff, byteSize);
        }
        rt.openVecLen[sid]++;
    }

    public static void vecFlushLen(int sid, GvmRuntime rt) {
        long hdr = rt.openVecHdr[sid];
        if (hdr >= 0L) {
            rt.stacks[sid].putLong((int) hdr, rt.openVecLen[sid]);
        }
    }

    public static void vecClose(int sid, GvmRuntime rt) {
        long hdr = rt.openVecHdr[sid];
        if (hdr >= 0L) {
            rt.stacks[sid].putLong((int) hdr, rt.openVecLen[sid]);
            rt.openVecHdr[sid] = -1L;
            rt.openVecLen[sid] = 0L;
        }
    }

    public static long vecLen(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        return rt.stacks[sid].getLong((int) ref);
    }

    public static long vecGetI64(long ref, long idx, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        int off = (int) ref;
        ByteBuffer seg = rt.stacks[sid];
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getLong(off + 8 + ((int) idx << 3));
    }

    public static void vecSetI64(long ref, long idx, long val, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        int off = (int) ref;
        ByteBuffer seg = rt.stacks[sid];
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        seg.putLong(off + 8 + ((int) idx << 3), val);
    }

    public static double vecGetF64(long ref, long idx, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        int off = (int) ref;
        ByteBuffer seg = rt.stacks[sid];
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getDouble(off + 8 + ((int) idx << 3));
    }

    public static void vecSetF64(long ref, long idx, double val, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        int off = (int) ref;
        ByteBuffer seg = rt.stacks[sid];
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        seg.putDouble(off + 8 + ((int) idx << 3), val);
    }

    public static long vecGetElemRef(long ref, long idx, int elemSize, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        int off = (int) ref;
        long len = rt.stacks[sid].getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return ((long) sid << 56) | ((off + 8 + (int) idx * elemSize) & 0xFFFFFFFFL);
    }

    public static long vecGetStructField(long ref, long idx, int elemSize, int fieldOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        int off = (int) ref;
        ByteBuffer seg = rt.stacks[sid];
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getLong(off + 8 + (int) idx * elemSize + fieldOff);
    }

    public static long vecLenSeg(long ref, ByteBuffer seg) {
        return seg.getLong((int) ref);
    }

    public static long vecGetI64Seg(long ref, long idx, ByteBuffer seg) {
        int off = (int) ref;
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getLong(off + 8 + ((int) idx << 3));
    }

    public static void vecSetI64Seg(long ref, long idx, long val, ByteBuffer seg) {
        int off = (int) ref;
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        seg.putLong(off + 8 + ((int) idx << 3), val);
    }

    public static double vecGetF64Seg(long ref, long idx, ByteBuffer seg) {
        int off = (int) ref;
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getDouble(off + 8 + ((int) idx << 3));
    }

    public static void vecSetF64Seg(long ref, long idx, double val, ByteBuffer seg) {
        int off = (int) ref;
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        seg.putDouble(off + 8 + ((int) idx << 3), val);
    }

    public static long vecGetElemRefSeg(long ref, long idx, int elemSize, ByteBuffer seg) {
        long len = seg.getLong((int) ref);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return ref + 8L + idx * elemSize;
    }

    public static long vecGetElemRefLen(long ref, long idx, int elemSize, int len) {
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return ref + 8L + idx * elemSize;
    }

    public static long vecGetElemRefLenInt(long ref, int idx, int elemSize, int len) {
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        return ref + 8L + ((long) idx * elemSize);
    }

    public static long vecGetElemRefSegInt(long ref, int idx, int elemSize, ByteBuffer seg) {
        int len = (int) seg.getLong((int) ref);
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        return ref + 8L + ((long) idx * elemSize);
    }

    public static long vecGetI64LenInt(long ref, int idx, ByteBuffer seg, int len) {
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        return seg.getLong((int) ref + 8 + (idx << 3));
    }

    public static void vecSetI64LenInt(long ref, int idx, long val, ByteBuffer seg, int len) {
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        seg.putLong((int) ref + 8 + (idx << 3), val);
    }

    public static double vecGetF64LenInt(long ref, int idx, ByteBuffer seg, int len) {
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        return seg.getDouble((int) ref + 8 + (idx << 3));
    }

    public static void vecSetF64LenInt(long ref, int idx, double val, ByteBuffer seg, int len) {
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        seg.putDouble((int) ref + 8 + (idx << 3), val);
    }

    public static long vecGetI64SegInt(long ref, int idx, ByteBuffer seg) {
        int off = (int) ref;
        int len = (int) seg.getLong(off);
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        return seg.getLong(off + 8 + (idx << 3));
    }

    public static void vecSetI64SegInt(long ref, int idx, long val, ByteBuffer seg) {
        int off = (int) ref;
        int len = (int) seg.getLong(off);
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        seg.putLong(off + 8 + (idx << 3), val);
    }

    public static double vecGetF64SegInt(long ref, int idx, ByteBuffer seg) {
        int off = (int) ref;
        int len = (int) seg.getLong(off);
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        return seg.getDouble(off + 8 + (idx << 3));
    }

    public static void vecSetF64SegInt(long ref, int idx, double val, ByteBuffer seg) {
        int off = (int) ref;
        int len = (int) seg.getLong(off);
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        seg.putDouble(off + 8 + (idx << 3), val);
    }

    public static long vecGetStructFieldLenInt(long ref, int idx, int elemSize, int fieldOff, ByteBuffer seg, int len) {
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        return seg.getLong((int) ref + 8 + idx * elemSize + fieldOff);
    }

    public static double vecGetStructFieldF64LenInt(long ref, int idx, int elemSize, int fieldOff, ByteBuffer seg, int len) {
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        return seg.getDouble((int) ref + 8 + idx * elemSize + fieldOff);
    }

    public static void vecSetStructFieldLenInt(long ref, int idx, long val, int elemSize, int fieldOff, ByteBuffer seg, int len) {
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        seg.putLong((int) ref + 8 + idx * elemSize + fieldOff, val);
    }

    public static void vecSetStructFieldF64LenInt(long ref, int idx, double val, int elemSize, int fieldOff, ByteBuffer seg, int len) {
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        seg.putDouble((int) ref + 8 + idx * elemSize + fieldOff, val);
    }

    public static long vecGetStructFieldSegInt(long ref, int idx, int elemSize, int fieldOff, ByteBuffer seg) {
        int off = (int) ref;
        int len = (int) seg.getLong(off);
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        return seg.getLong(off + 8 + idx * elemSize + fieldOff);
    }

    public static double vecGetStructFieldF64SegInt(long ref, int idx, int elemSize, int fieldOff, ByteBuffer seg) {
        int off = (int) ref;
        int len = (int) seg.getLong(off);
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        return seg.getDouble(off + 8 + idx * elemSize + fieldOff);
    }

    public static void vecSetStructFieldSegInt(long ref, int idx, long val, int elemSize, int fieldOff, ByteBuffer seg) {
        int off = (int) ref;
        int len = (int) seg.getLong(off);
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        seg.putLong(off + 8 + idx * elemSize + fieldOff, val);
    }

    public static void vecSetStructFieldF64SegInt(long ref, int idx, double val, int elemSize, int fieldOff, ByteBuffer seg) {
        int off = (int) ref;
        int len = (int) seg.getLong(off);
        if (Integer.compareUnsigned(idx, len) >= 0) throw oobInt(idx, len);
        seg.putDouble(off + 8 + idx * elemSize + fieldOff, val);
    }

    public static long vecGetI64Len(long ref, long idx, ByteBuffer seg, int len) {
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getLong((int) ref + 8 + ((int) idx << 3));
    }

    public static void vecSetI64Len(long ref, long idx, long val, ByteBuffer seg, int len) {
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        seg.putLong((int) ref + 8 + ((int) idx << 3), val);
    }

    public static double vecGetF64Len(long ref, long idx, ByteBuffer seg, int len) {
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getDouble((int) ref + 8 + ((int) idx << 3));
    }

    public static void vecSetF64Len(long ref, long idx, double val, ByteBuffer seg, int len) {
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        seg.putDouble((int) ref + 8 + ((int) idx << 3), val);
    }

    public static long vecGetStructFieldLen(long ref, long idx, int elemSize, int fieldOff, ByteBuffer seg, int len) {
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getLong((int) ref + 8 + (int) idx * elemSize + fieldOff);
    }

    public static double vecGetStructFieldF64Len(long ref, long idx, int elemSize, int fieldOff, ByteBuffer seg, int len) {
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getDouble((int) ref + 8 + (int) idx * elemSize + fieldOff);
    }

    public static void vecSetStructFieldLen(long ref, long idx, long val, int elemSize, int fieldOff, ByteBuffer seg, int len) {
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        seg.putLong((int) ref + 8 + (int) idx * elemSize + fieldOff, val);
    }

    public static void vecSetStructFieldF64Len(long ref, long idx, double val, int elemSize, int fieldOff, ByteBuffer seg, int len) {
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        seg.putDouble((int) ref + 8 + (int) idx * elemSize + fieldOff, val);
    }

    public static long vecGetStructFieldSeg(long ref, long idx, int elemSize, int fieldOff, ByteBuffer seg) {
        int off = (int) ref;
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getLong(off + 8 + (int) idx * elemSize + fieldOff);
    }

    public static double vecGetStructFieldF64Seg(long ref, long idx, int elemSize, int fieldOff, ByteBuffer seg) {
        int off = (int) ref;
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getDouble(off + 8 + (int) idx * elemSize + fieldOff);
    }

    public static void vecSetStructFieldSeg(long ref, long idx, long val, int elemSize, int fieldOff, ByteBuffer seg) {
        int off = (int) ref;
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        seg.putLong(off + 8 + (int) idx * elemSize + fieldOff, val);
    }

    public static void vecSetStructFieldF64Seg(long ref, long idx, double val, int elemSize, int fieldOff, ByteBuffer seg) {
        int off = (int) ref;
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        seg.putDouble(off + 8 + (int) idx * elemSize + fieldOff, val);
    }

    public static double vecGetStructFieldF64(long ref, long idx, int elemSize, int fieldOff, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        int off = (int) ref;
        ByteBuffer seg = rt.stacks[sid];
        long len = seg.getLong(off);
        if (Long.compareUnsigned(idx, len) >= 0) throw oob(idx, len);
        return seg.getDouble(off + 8 + (int) idx * elemSize + fieldOff);
    }

    // -----------------------------------------------------------------------
    // Inline Strings
    // -----------------------------------------------------------------------

    private static ByteBuffer strSeg(int sid, GvmRuntime rt) {
        return sid == STATIC_STACK_ID ? STATIC_SEG : rt.stacks[sid];
    }

    public static long strConcat(long aRef, long bRef, int sid, GvmRuntime rt) {
        int aSid = (int) (aRef >>> 56);
        int aOff = (int) aRef;
        int bSid = (int) (bRef >>> 56);
        int bOff = (int) bRef;
        ByteBuffer aSeg = strSeg(aSid, rt);
        ByteBuffer bSeg = strSeg(bSid, rt);
        int aLen = (int) aSeg.getLong(aOff);
        int bLen = (int) bSeg.getLong(bOff);
        int total = aLen + bLen;
        int dstOff = (int) bump(sid, 8L + total, rt);
        // Re-fetch buffers after bump() in case arena backing buffer grew
        aSeg = strSeg(aSid, rt);
        bSeg = strSeg(bSid, rt);
        ByteBuffer dstSeg = rt.stacks[sid];
        dstSeg.putLong(dstOff, total);
        if (aLen > 0) {
            dstSeg.put(dstOff + 8, aSeg, aOff + 8, aLen);
        }
        if (bLen > 0) {
            dstSeg.put(dstOff + 8 + aLen, bSeg, bOff + 8, bLen);
        }
        return ((long) sid << 56) | (dstOff & 0xFFFFFFFFL);
    }

    public static long strLen(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        return strSeg(sid, rt).getLong((int) ref);
    }

    public static long strEq(long aRef, long bRef, GvmRuntime rt) {
        if (aRef == bRef) return 1L;
        int aSid = (int) (aRef >>> 56);
        int aOff = (int) aRef;
        int bSid = (int) (bRef >>> 56);
        int bOff = (int) bRef;
        ByteBuffer aSeg = strSeg(aSid, rt);
        ByteBuffer bSeg = strSeg(bSid, rt);
        int aLen = (int) aSeg.getLong(aOff);
        int bLen = (int) bSeg.getLong(bOff);
        if (aLen != bLen) {
            return 0L;
        }
        int i = 0;
        int limit8 = aLen & ~7;
        for (; i < limit8; i += 8) {
            if (aSeg.getLong(aOff + 8 + i) != bSeg.getLong(bOff + 8 + i)) {
                return 0L;
            }
        }
        for (; i < aLen; i++) {
            if (aSeg.get(aOff + 8 + i) != bSeg.get(bOff + 8 + i)) {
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
        int totalBytes = (int) (MAP_HEADER_SIZE + cap * MAP_SLOT_SIZE);
        int off = (int) bumpAligned(sid, totalBytes, rt);
        ByteBuffer seg = rt.stacks[sid];
        seg.putLong(off, cap);
        seg.putLong(off + 8, 0L);
        for (int p = MAP_HEADER_SIZE; p < totalBytes; p += MAP_SLOT_SIZE) {
            seg.putLong(off + p, 0L);
        }
        return ((long) sid << 56) | (off & 0xFFFFFFFFL);
    }

    public static void mapSet(long mapRef, long key, long val, GvmRuntime rt) {
        int sid = (int) (mapRef >>> 56);
        int off = (int) mapRef;
        ByteBuffer seg = rt.stacks[sid];
        long cap = seg.getLong(off);
        long count = seg.getLong(off + 8);
        long idx = mapHash(key, cap);
        int firstTomb = -1;
        for (long i = 0; i < cap; i++) {
            int slotOff = off + MAP_HEADER_SIZE + (int) idx * MAP_SLOT_SIZE;
            long state = seg.getLong(slotOff);
            if (state == 0L) {
                int target = firstTomb >= 0 ? firstTomb : slotOff;
                seg.putLong(target, 1L);
                seg.putLong(target + 8, key);
                seg.putLong(target + 16, val);
                seg.putLong(off + 8, count + 1L);
                return;
            }
            if (state == 1L && seg.getLong(slotOff + 8) == key) {
                seg.putLong(slotOff + 16, val);
                return;
            }
            if (state == 2L && firstTomb < 0) {
                firstTomb = slotOff;
            }
            idx = (idx + 1L) & (cap - 1L);
        }
        if (firstTomb >= 0) {
            seg.putLong(firstTomb, 1L);
            seg.putLong(firstTomb + 8, key);
            seg.putLong(firstTomb + 16, val);
            seg.putLong(off + 8, count + 1L);
            return;
        }
        throw new RuntimeException("Inline DataStack HashMap full (capacity=" + cap + ")");
    }

    public static long mapGet(long mapRef, long key, GvmRuntime rt) {
        int sid = (int) (mapRef >>> 56);
        int off = (int) mapRef;
        ByteBuffer seg = rt.stacks[sid];
        long cap = seg.getLong(off);
        long idx = mapHash(key, cap);
        for (long i = 0; i < cap; i++) {
            int slotOff = off + MAP_HEADER_SIZE + (int) idx * MAP_SLOT_SIZE;
            long state = seg.getLong(slotOff);
            if (state == 0L) {
                return 0L;
            }
            if (state == 1L && seg.getLong(slotOff + 8) == key) {
                return seg.getLong(slotOff + 16);
            }
            idx = (idx + 1L) & (cap - 1L);
        }
        return 0L;
    }

    public static long mapLen(long mapRef, GvmRuntime rt) {
        int sid = (int) (mapRef >>> 56);
        return rt.stacks[sid].getLong((int) mapRef + 8);
    }

    public static void mapDelete(long mapRef, long key, GvmRuntime rt) {
        int sid = (int) (mapRef >>> 56);
        int off = (int) mapRef;
        ByteBuffer seg = rt.stacks[sid];
        long cap = seg.getLong(off);
        long count = seg.getLong(off + 8);
        long idx = mapHash(key, cap);
        for (long i = 0; i < cap; i++) {
            int slotOff = off + MAP_HEADER_SIZE + (int) idx * MAP_SLOT_SIZE;
            long state = seg.getLong(slotOff);
            if (state == 0L) {
                return;
            }
            if (state == 1L && seg.getLong(slotOff + 8) == key) {
                seg.putLong(slotOff, 2L);
                seg.putLong(off + 8, count - 1L);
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
        int srcOff = (int) srcRef;
        int dstOff = (int) bumpAligned(sid, unionSize, rt);
        ByteBuffer dstSeg = rt.stacks[sid];
        ByteBuffer srcSeg = rt.stacks[srcSid];
        dstSeg.putLong(dstOff, tag);
        if (srcSize <= 64) {
            for (int p = 0; p < srcSize; p += 8) {
                dstSeg.putLong(dstOff + 8 + p, srcSeg.getLong(srcOff + p));
            }
        } else {
            dstSeg.put(dstOff + 8, srcSeg, srcOff, srcSize);
        }
        for (int p = 8 + srcSize; p < unionSize; p += 8) {
            dstSeg.putLong(dstOff + p, 0L);
        }
        return ((long) sid << 56) | (dstOff & 0xFFFFFFFFL);
    }

    public static long unionTag(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        return rt.stacks[sid].getLong((int) ref);
    }

    // -----------------------------------------------------------------------
    // Diagnostics / Printing
    // -----------------------------------------------------------------------

    public static String formatManaged(GvmArena arena, String className) {
        String mode = arena.isAutoManaged() ? "auto" : (arena.isPooled() ? "pooled" : "confined");
        return className + "[offHeap=" + arena.usedBytes() + "B, mode=" + mode + "]";
    }

    public static void printI32(int val, GvmRuntime rt) {
        System.out.println(val);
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
        int off = (int) ref;
        ByteBuffer seg = rt.stacks[sid];
        long len = seg.getLong(off);
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < len; i++) {
            if (i > 0) sb.append(", ");
            sb.append(seg.getLong(off + 8 + (i << 3)));
        }
        sb.append(']');
        System.out.println(sb.toString());
    }

    // -----------------------------------------------------------------------
    // Interop Marshaling Helpers (GC Java <-> Zero-GC GVM Boundary)
    // -----------------------------------------------------------------------

    public static long copyLongArrayToStack(long[] arr, int sid, GvmRuntime rt) {
        int off = (int) bumpAligned(sid, 8L + ((long) arr.length << 3), rt);
        ByteBuffer seg = rt.stacks[sid];
        seg.putLong(off, arr.length);
        for (int i = 0; i < arr.length; i++) {
            seg.putLong(off + 8 + (i << 3), arr[i]);
        }
        return ((long) sid << 56) | (off & 0xFFFFFFFFL);
    }

    public static long[] copyVecI64ToJava(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        int off = (int) ref;
        ByteBuffer seg = rt.stacks[sid];
        int len = (int) seg.getLong(off);
        long[] out = new long[len];
        for (int i = 0; i < len; i++) {
            out[i] = seg.getLong(off + 8 + (i << 3));
        }
        return out;
    }

    public static long copyStrToStack(String s, int sid, GvmRuntime rt) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        int off = (int) bump(sid, 8L + bytes.length, rt);
        ByteBuffer seg = rt.stacks[sid];
        seg.putLong(off, bytes.length);
        for (int i = 0; i < bytes.length; i++) {
            seg.put(off + 8 + i, bytes[i]);
        }
        return ((long) sid << 56) | (off & 0xFFFFFFFFL);
    }

    public static String copyStrToJava(long ref, GvmRuntime rt) {
        int sid = (int) (ref >>> 56);
        int off = (int) ref;
        ByteBuffer seg = strSeg(sid, rt);
        int len = (int) seg.getLong(off);
        byte[] bytes = new byte[len];
        for (int i = 0; i < len; i++) {
            bytes[i] = seg.get(off + 8 + i);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
