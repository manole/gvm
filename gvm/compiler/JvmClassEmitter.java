package gvm.compiler;

import gvm.compiler.Bytecode.*;
import gvm.compiler.Bytecode.Module;
import gvm.compiler.Verifier.FrameState;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Pure-Java binary JVM .class bytecode emitter (0xCAFEBABE, version 49.0) targeting
 * off-heap GvmRuntime Data Stacks on OpenJDK 22+/25.
 */
public final class JvmClassEmitter {
    private static final String RT_INTERNAL = "gvm/runtime/GvmRuntime";
    private static final String RT_DESC = "L" + RT_INTERNAL + ";";
    private static final String SEG_DESC = "Ljava/nio/ByteBuffer;";
    private static final String SEG_ARR_DESC = "[" + SEG_DESC;
    private static final String ARENA_INTERNAL = "gvm/runtime/GvmArena";
    private static final String ARENA_DESC = "L" + ARENA_INTERNAL + ";";
    private static final String MANAGED_INTERNAL = "gvm/runtime/GvmManaged";

    // Precomputed runtime method descriptors (avoids per-instruction string concatenation)
    private static final String DESC_RT_I_V = "(I" + RT_DESC + ")V";
    private static final String DESC_RT_I_J = "(I" + RT_DESC + ")J";
    private static final String DESC_RT_I_SEG = "(I" + RT_DESC + ")" + SEG_DESC;
    private static final String DESC_RT_II_J = "(II" + RT_DESC + ")J";
    private static final String DESC_RT_IJ_V = "(IJ" + RT_DESC + ")V";
    private static final String DESC_RT_JI_V = "(JI" + RT_DESC + ")V";
    private static final String DESC_RT_DI_V = "(DI" + RT_DESC + ")V";
    private static final String DESC_RT_JII_V = "(JII" + RT_DESC + ")V";
    private static final String DESC_RT_JI_J = "(JI" + RT_DESC + ")J";
    private static final String DESC_RT_JI_D = "(JI" + RT_DESC + ")D";
    private static final String DESC_RT_JJI_V = "(JJI" + RT_DESC + ")V";
    private static final String DESC_RT_JDI_V = "(JDI" + RT_DESC + ")V";
    private static final String DESC_RT_J_J = "(J" + RT_DESC + ")J";
    private static final String DESC_RT_JJ_J = "(JJ" + RT_DESC + ")J";
    private static final String DESC_RT_JJ_D = "(JJ" + RT_DESC + ")D";
    private static final String DESC_RT_JJ_V = "(JJ" + RT_DESC + ")V";
    private static final String DESC_RT_JJJ_V = "(JJJ" + RT_DESC + ")V";
    private static final String DESC_RT_JJD_V = "(JJD" + RT_DESC + ")V";
    private static final String DESC_RT_JJI_J = "(JJI" + RT_DESC + ")J";
    private static final String DESC_RT_JIIII_J = "(JIIII" + RT_DESC + ")J";
    private static final String DESC_RT_J_V = "(J" + RT_DESC + ")V";
    private static final String DESC_RT_D_V = "(D" + RT_DESC + ")V";
    private static final String DESC_SEG_JI_J = "(JI" + SEG_DESC + ")J";
    private static final String DESC_SEG_JI_D = "(JI" + SEG_DESC + ")D";
    private static final String DESC_SEG_JJ_J = "(JJ" + SEG_DESC + ")J";
    private static final String DESC_SEG_JJ_D = "(JJ" + SEG_DESC + ")D";
    private static final String DESC_SEG_JIJ_V = "(JIJ" + SEG_DESC + ")V";
    private static final String DESC_SEG_JID_V = "(JID" + SEG_DESC + ")V";
    private static final String DESC_SEG_JJJ_V = "(JJJ" + SEG_DESC + ")V";
    private static final String DESC_SEG_JJD_V = "(JJD" + SEG_DESC + ")V";
    private static final String DESC_SEG_JII_J = "(JII" + SEG_DESC + ")J";
    private static final String DESC_SEG_JJI_J = "(JJI" + SEG_DESC + ")J";
    private static final String DESC_SEG_JIII_J = "(JIII" + SEG_DESC + ")J";
    private static final String DESC_SEG_JIII_D = "(JIII" + SEG_DESC + ")D";
    private static final String DESC_SEG_JJII_J = "(JJII" + SEG_DESC + ")J";
    private static final String DESC_SEG_JJII_D = "(JJII" + SEG_DESC + ")D";
    private static final String DESC_SEG_JIDII_V = "(JIDII" + SEG_DESC + ")V";
    private static final String DESC_SEG_JIJII_V = "(JIJII" + SEG_DESC + ")V";
    private static final String DESC_SEG_JJDII_V = "(JJDII" + SEG_DESC + ")V";
    private static final String DESC_SEG_JJJII_V = "(JJJII" + SEG_DESC + ")V";
    private static final String DESC_LEN_JI_J = "(JI" + SEG_DESC + "I)J";
    private static final String DESC_LEN_JI_D = "(JI" + SEG_DESC + "I)D";
    private static final String DESC_LEN_JJ_J = "(JJ" + SEG_DESC + "I)J";
    private static final String DESC_LEN_JJ_D = "(JJ" + SEG_DESC + "I)D";
    private static final String DESC_LEN_JIJ_V = "(JIJ" + SEG_DESC + "I)V";
    private static final String DESC_LEN_JID_V = "(JID" + SEG_DESC + "I)V";
    private static final String DESC_LEN_JJJ_V = "(JJJ" + SEG_DESC + "I)V";
    private static final String DESC_LEN_JJD_V = "(JJD" + SEG_DESC + "I)V";
    private static final String DESC_LEN_JIII_J = "(JIII" + SEG_DESC + "I)J";
    private static final String DESC_LEN_JIII_D = "(JIII" + SEG_DESC + "I)D";
    private static final String DESC_LEN_JJII_J = "(JJII" + SEG_DESC + "I)J";
    private static final String DESC_LEN_JJII_D = "(JJII" + SEG_DESC + "I)D";
    private static final String DESC_LEN_JIDII_V = "(JIDII" + SEG_DESC + "I)V";
    private static final String DESC_LEN_JIJII_V = "(JIJII" + SEG_DESC + "I)V";
    private static final String DESC_LEN_JJDII_V = "(JJDII" + SEG_DESC + "I)V";
    private static final String DESC_LEN_JJJII_V = "(JJJII" + SEG_DESC + "I)V";
    private static final String DESC_BB_PUT_LONG = "(IJ)Ljava/nio/ByteBuffer;";
    private static final String DESC_BB_PUT_DOUBLE = "(ID)Ljava/nio/ByteBuffer;";

    // JVM Opcodes
    private static final int OP_ICONST_0 = 0x03;
    private static final int OP_ICONST_1 = 0x04;
    private static final int OP_LCONST_0 = 0x09;
    private static final int OP_LCONST_1 = 0x0A;
    private static final int OP_DCONST_0 = 0x0E;
    private static final int OP_DCONST_1 = 0x0F;
    private static final int OP_BIPUSH = 0x10;
    private static final int OP_SIPUSH = 0x11;
    private static final int OP_LDC_W = 0x13;
    private static final int OP_LDC2_W = 0x14;
    private static final int OP_ILOAD = 0x15;
    private static final int OP_LLOAD = 0x16;
    private static final int OP_DLOAD = 0x18;
    private static final int OP_ALOAD = 0x19;
    private static final int OP_LALOAD = 0x2F;
    private static final int OP_AALOAD = 0x32;
    private static final int OP_ISTORE = 0x36;
    private static final int OP_LSTORE = 0x37;
    private static final int OP_DSTORE = 0x39;
    private static final int OP_ASTORE = 0x3A;
    private static final int OP_LASTORE = 0x50;
    private static final int OP_POP = 0x57;
    private static final int OP_POP2 = 0x58;
    private static final int OP_DUP = 0x59;
    private static final int OP_DUP2 = 0x5C;
    private static final int OP_SWAP = 0x5F;
    private static final int OP_IADD = 0x60;
    private static final int OP_LADD = 0x61;
    private static final int OP_DADD = 0x63;
    private static final int OP_ISUB = 0x64;
    private static final int OP_LSUB = 0x65;
    private static final int OP_DSUB = 0x67;
    private static final int OP_IMUL = 0x68;
    private static final int OP_LMUL = 0x69;
    private static final int OP_DMUL = 0x6B;
    private static final int OP_IDIV = 0x6C;
    private static final int OP_LDIV = 0x6D;
    private static final int OP_DDIV = 0x6F;
    private static final int OP_IREM = 0x70;
    private static final int OP_LREM = 0x71;
    private static final int OP_INEG = 0x74;
    private static final int OP_LNEG = 0x75;
    private static final int OP_DNEG = 0x77;
    private static final int OP_ISHL = 0x78;
    private static final int OP_LSHL = 0x79;
    private static final int OP_ISHR = 0x7A;
    private static final int OP_LSHR = 0x7B;
    private static final int OP_IUSHR = 0x7C;
    private static final int OP_LUSHR = 0x7D;
    private static final int OP_IAND = 0x7E;
    private static final int OP_LAND = 0x7F;
    private static final int OP_IOR = 0x80;
    private static final int OP_LOR = 0x81;
    private static final int OP_IXOR = 0x82;
    private static final int OP_LXOR = 0x83;
    private static final int OP_IINC = 0x84;
    private static final int OP_I2L = 0x85;
    private static final int OP_I2D = 0x87;
    private static final int OP_L2I = 0x88;
    private static final int OP_L2D = 0x8A;
    private static final int OP_D2I = 0x8E;
    private static final int OP_D2L = 0x8F;
    private static final int OP_LCMP = 0x94;
    private static final int OP_DCMPL = 0x97;
    private static final int OP_DCMPG = 0x98;
    private static final int OP_IFEQ = 0x99;
    private static final int OP_IFNE = 0x9A;
    private static final int OP_IFLT = 0x9B;
    private static final int OP_IFGE = 0x9C;
    private static final int OP_IFGT = 0x9D;
    private static final int OP_IFLE = 0x9E;
    private static final int OP_IF_ICMPEQ = 0x9F;
    private static final int OP_IF_ICMPNE = 0xA0;
    private static final int OP_IF_ICMPLT = 0xA1;
    private static final int OP_IF_ICMPGE = 0xA2;
    private static final int OP_IF_ICMPGT = 0xA3;
    private static final int OP_IF_ICMPLE = 0xA4;
    private static final int OP_GOTO = 0xA7;
    private static final int OP_IRETURN = 0xAC;
    private static final int OP_LRETURN = 0xAD;
    private static final int OP_DRETURN = 0xAF;
    private static final int OP_ARETURN = 0xB0;
    private static final int OP_RETURN = 0xB1;
    private static final int OP_GETSTATIC = 0xB2;
    private static final int OP_PUTSTATIC = 0xB3;
    private static final int OP_GETFIELD = 0xB4;
    private static final int OP_PUTFIELD = 0xB5;
    private static final int OP_INVOKEVIRTUAL = 0xB6;
    private static final int OP_INVOKESPECIAL = 0xB7;
    private static final int OP_INVOKESTATIC = 0xB8;
    private static final int OP_NEW = 0xBB;
    private static final int OP_NEWARRAY = 0xBC;
    private static final int OP_ATHROW = 0xBF;
    private static final int OP_WIDE = 0xC4;
    private static final int OP_GOTO_W = 0xC8;

    private static final int T_LONG = 11;
    private static final int ACC_PUBLIC = 0x0001;
    private static final int ACC_PRIVATE = 0x0002;
    private static final int ACC_STATIC = 0x0008;
    private static final int ACC_FINAL = 0x0010;
    private static final int ACC_SUPER = 0x0020;

    private static final class ConstantPool {
        private final ByteArrayOutputStream raw = new ByteArrayOutputStream();
        private final DataOutputStream dos = new DataOutputStream(raw);
        private final Map<String, Integer> cache = new HashMap<>();
        private int nextIdx = 1;

        private int addNew(String key, int slots, Writer w) {
            int idx = nextIdx;
            cache.put(key, idx);
            try {
                w.write(dos);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            nextIdx += slots;
            return idx;
        }

        private int add(String key, int slots, Writer w) {
            Integer existing = cache.get(key);
            if (existing != null) return existing;
            return addNew(key, slots, w);
        }

        @FunctionalInterface
        private interface Writer { void write(DataOutputStream d) throws IOException; }

        int utf8(String s) {
            String key = "U:" + s;
            Integer existing = cache.get(key);
            if (existing != null) return existing;
            return addNew(key, 1, d -> {
                byte[] b = s.getBytes(StandardCharsets.UTF_8);
                d.writeByte(1);
                d.writeShort(b.length);
                d.write(b);
            });
        }

        int integer(int v) {
            return add("I:" + v, 1, d -> { d.writeByte(3); d.writeInt(v); });
        }

        int longVal(long v) {
            return add("J:" + v, 2, d -> { d.writeByte(5); d.writeLong(v); });
        }

        int doubleVal(double v) {
            long bits = Double.doubleToRawLongBits(v);
            return add("D:" + bits, 2, d -> { d.writeByte(6); d.writeLong(bits); });
        }

        int cls(String internalName) {
            String key = "C:" + internalName;
            Integer existing = cache.get(key);
            if (existing != null) return existing;
            int ni = utf8(internalName);
            return addNew(key, 1, d -> { d.writeByte(7); d.writeShort(ni); });
        }

        int string(String s) {
            String key = "S:" + s;
            Integer existing = cache.get(key);
            if (existing != null) return existing;
            int ui = utf8(s);
            return addNew(key, 1, d -> { d.writeByte(8); d.writeShort(ui); });
        }

        int nat(String name, String desc) {
            String key = "N:" + name + ":" + desc;
            Integer existing = cache.get(key);
            if (existing != null) return existing;
            int ni = utf8(name);
            int di = utf8(desc);
            return addNew(key, 1, d -> { d.writeByte(12); d.writeShort(ni); d.writeShort(di); });
        }

        int fieldref(String cls, String name, String desc) {
            String key = "F:" + cls + "." + name + ":" + desc;
            Integer existing = cache.get(key);
            if (existing != null) return existing;
            int ci = cls(cls);
            int nti = nat(name, desc);
            return addNew(key, 1, d -> { d.writeByte(9); d.writeShort(ci); d.writeShort(nti); });
        }

        int methodref(String cls, String name, String desc) {
            String key = "M:" + cls + "." + name + ":" + desc;
            Integer existing = cache.get(key);
            if (existing != null) return existing;
            int ci = cls(cls);
            int nti = nat(name, desc);
            return addNew(key, 1, d -> { d.writeByte(10); d.writeShort(ci); d.writeShort(nti); });
        }

        void writeTo(DataOutputStream out) throws IOException {
            out.writeShort(nextIdx);
            out.write(raw.toByteArray());
        }
    }

    private static final class CodeBuf {
        private final ConstantPool cp;
        private byte[] data = new byte[256];
        private int len = 0;

        CodeBuf(ConstantPool cp) { this.cp = cp; }

        int pos() { return len; }

        private void ensure(int extra) {
            if (len + extra > data.length) {
                data = Arrays.copyOf(data, Math.max(data.length * 2, len + extra));
            }
        }

        void u1(int v) { ensure(1); data[len++] = (byte) v; }
        void u2(int v) { ensure(2); data[len++] = (byte) (v >>> 8); data[len++] = (byte) v; }
        void i2(int v) { u2(v); }
        void i4(int v) {
            ensure(4);
            data[len++] = (byte) (v >>> 24);
            data[len++] = (byte) (v >>> 16);
            data[len++] = (byte) (v >>> 8);
            data[len++] = (byte) v;
        }

        void patchI2(int offset, int v) {
            if (v < -32768 || v > 32767) {
                throw new IllegalStateException("Short branch offset overflow: " + v);
            }
            data[offset] = (byte) (v >>> 8);
            data[offset + 1] = (byte) v;
        }

        void patchI4(int offset, int v) {
            data[offset] = (byte) (v >>> 24);
            data[offset + 1] = (byte) (v >>> 16);
            data[offset + 2] = (byte) (v >>> 8);
            data[offset + 3] = (byte) v;
        }

        void pushInt(int v) {
            if (v >= -1 && v <= 5) u1(OP_ICONST_0 + v);
            else if (v >= -128 && v <= 127) { u1(OP_BIPUSH); u1(v); }
            else if (v >= -32768 && v <= 32767) { u1(OP_SIPUSH); i2(v); }
            else { u1(OP_LDC_W); u2(cp.integer(v)); }
        }

        void pushLong(long v) {
            if (v == 0L) u1(OP_LCONST_0);
            else if (v == 1L) u1(OP_LCONST_1);
            else { u1(OP_LDC2_W); u2(cp.longVal(v)); }
        }

        void pushDouble(double v) {
            if (Double.doubleToRawLongBits(v) == 0L) u1(OP_DCONST_0);
            else if (v == 1.0) u1(OP_DCONST_1);
            else { u1(OP_LDC2_W); u2(cp.doubleVal(v)); }
        }

        void varOp(int op, int slot) {
            if (slot < 256) { u1(op); u1(slot); }
            else { u1(OP_WIDE); u1(op); u2(slot); }
        }

        void invokestatic(String cls, String name, String desc) {
            u1(OP_INVOKESTATIC);
            u2(cp.methodref(cls, name, desc));
        }

        void invokevirtual(String cls, String name, String desc) {
            u1(OP_INVOKEVIRTUAL);
            u2(cp.methodref(cls, name, desc));
        }

        void invokespecial(String cls, String name, String desc) {
            u1(OP_INVOKESPECIAL);
            u2(cp.methodref(cls, name, desc));
        }

        void newObj(String cls) {
            u1(OP_NEW);
            u2(cp.cls(cls));
        }

        void getfield(String cls, String name, String desc) {
            u1(OP_GETFIELD);
            u2(cp.fieldref(cls, name, desc));
        }

        void putfield(String cls, String name, String desc) {
            u1(OP_PUTFIELD);
            u2(cp.fieldref(cls, name, desc));
        }

        void getstatic(String cls, String name, String desc) {
            u1(OP_GETSTATIC);
            u2(cp.fieldref(cls, name, desc));
        }

        void putstatic(String cls, String name, String desc) {
            u1(OP_PUTSTATIC);
            u2(cp.fieldref(cls, name, desc));
        }

        void emitCmpToLong(int cmpOp, int branchOp) {
            u1(cmpOp);
            u1(branchOp);
            i2(7);
            u1(OP_LCONST_0);
            u1(OP_GOTO);
            i2(4);
            u1(OP_LCONST_1);
        }

        void emitIntCmpToLong(int ifIcmpOp) {
            u1(ifIcmpOp);
            i2(7);
            u1(OP_LCONST_0);
            u1(OP_GOTO);
            i2(4);
            u1(OP_LCONST_1);
        }

        byte[] toBytes() { return Arrays.copyOf(data, len); }
    }

    private record ExcEntry(int startPc, int endPc, int handlerPc, int catchType) {}

    private record MethodRec(int access, String name, String desc, byte[] code, int maxStack, int maxLocals, List<ExcEntry> exceptions) {
        MethodRec(int access, String name, String desc, byte[] code, int maxStack, int maxLocals) {
            this(access, name, desc, code, maxStack, maxLocals, List.of());
        }
    }

    private final Module module;
    private final String className;
    private final String simpleName;
    private final ConstantPool cp = new ConstantPool();
    private final List<MethodRec> methods = new ArrayList<>();
    private boolean hasManagedObjectApi = false;
    private boolean[] fnAllocates;
    private String[] fnInternalDesc;
    private List<FrameState[]> allFnStates;
    private List<int[][]> allFnParamSrc;
    private boolean[][] allFnRegionAccessed;
    private List<List<Integer>> allFnAccessedRegionList;
    private List<List<Integer>> allFnHoistedVecParams;
    private boolean[] fnHasFastAbi;
    private String[] fnFastName;
    private String[] fnFastDesc;

    public JvmClassEmitter(Module module, String className) {
        this.module = module;
        this.className = className;
        int slash = className.lastIndexOf('/');
        this.simpleName = slash >= 0 ? className.substring(slash + 1) : className;
    }

    public static byte[] compileModuleToClass(Module module, String className) {
        return new JvmClassEmitter(module, className).emitClassBytes();
    }

    public static Path emitClassFile(Module module, String className, Path outDir) throws IOException {
        byte[] data = compileModuleToClass(module, className);
        Path outPath = outDir.resolve(className + ".class");
        if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
        Files.write(outPath, data);
        return outPath;
    }

    private static String gvmJvmType(ValueType vt) {
        if (vt.kind() == TypeKind.VOID) return "V";
        if (vt.kind() == TypeKind.I32) return "I";
        if (vt.kind() == TypeKind.F64) return "D";
        return "J";
    }

    private static int gvmJvmSlotSize(ValueType vt) {
        return vt.kind() == TypeKind.I32 ? 1 : 2;
    }

    private static String internalFnDesc(FunctionDef fn) {
        StringBuilder sb = new StringBuilder("(");
        for (ValueType pt : fn.paramTypes) sb.append(gvmJvmType(pt));
        sb.append("I".repeat(fn.numRegions));
        sb.append(RT_DESC);
        sb.append(')');
        sb.append(fn.returnTypes.isEmpty() ? "V" : gvmJvmType(fn.returnTypes.get(0)));
        return sb.toString();
    }

    private static String bridgeParamDesc(ValueType vt) {
        if (vt.kind() == TypeKind.I32) return "I";
        if (vt.kind() == TypeKind.I64) return "J";
        if (vt.kind() == TypeKind.F64) return "D";
        if (vt.kind() == TypeKind.BOOL) return "Z";
        if (vt.isRef() && vt.elemKind() == TypeKind.I64 && vt.structIdx() == -1) return "[J";
        if (vt.isRefStr()) return "Ljava/lang/String;";
        return null;
    }

    private static String bridgeRetDesc(ValueType vt) {
        if (vt.kind() == TypeKind.VOID) return "V";
        return bridgeParamDesc(vt);
    }

    private boolean isArenaCreator(FunctionDef fn) {
        if (fn.arenaRegion < 0 || fn.returnTypes.size() != 1 || !fn.returnTypes.get(0).isRef()) {
            return false;
        }
        for (ValueType pt : fn.paramTypes) {
            if (pt.isRef()) return false;
        }
        return true;
    }

    private boolean isArenaInstanceOp(FunctionDef fn) {
        return fn.arenaRegion >= 0 && !fn.paramTypes.isEmpty() && fn.paramTypes.get(0).isRef();
    }

    private void computeAllocatingFunctions(List<List<int[]>> fnInvokes) {
        int n = module.functions.size();
        fnAllocates = new boolean[n];
        for (int i = 0; i < n; i++) {
            List<int[]> invokes = new ArrayList<>();
            List<Instruction> code = module.functions.get(i).code;
            for (int pc = 0; pc < code.size(); pc++) {
                Instruction ins = code.get(pc);
                switch (ins.op) {
                    case ALLOC_STRUCT, ALLOC_STRUCT_RAW, VEC_OPEN_I64, VEC_OPEN_F64, VEC_OPEN_STRUCT,
                         VEC_PUSH_I64, VEC_PUSH_F64, VEC_PUSH_STRUCT, VEC_EMPLACE_STRUCT,
                         STR_CONCAT, MAP_NEW, UNION_PACK -> fnAllocates[i] = true;
                    case INVOKE -> invokes.add(new int[]{pc, (int) ins.arg0});
                    default -> {}
                }
            }
            fnInvokes.add(invokes);
        }
        boolean changed;
        do {
            changed = false;
            for (int i = 0; i < n; i++) {
                if (fnAllocates[i]) continue;
                for (int[] inv : fnInvokes.get(i)) {
                    if (fnAllocates[inv[1]]) {
                        fnAllocates[i] = true;
                        changed = true;
                        break;
                    }
                }
            }
        } while (changed);
    }

    private void computeFastAbis(List<FrameState[]> verifiedStates, List<List<int[]>> fnInvokes) {
        int n = module.functions.size();
        allFnStates = verifiedStates;
        allFnParamSrc = new ArrayList<>(n);
        allFnRegionAccessed = new boolean[n][];
        allFnAccessedRegionList = new ArrayList<>(n);
        allFnHoistedVecParams = new ArrayList<>(n);
        fnHasFastAbi = new boolean[n];
        fnFastName = new String[n];
        fnFastDesc = new String[n];
        fnInternalDesc = new String[n];

        boolean[][] paramNeverStored = new boolean[n][];
        for (int i = 0; i < n; i++) {
            FunctionDef fn = module.functions.get(i);
            fnInternalDesc[i] = internalFnDesc(fn);
            FrameState[] states = verifiedStates.get(i);
            boolean[] regAcc = new boolean[fn.numRegions];
            allFnRegionAccessed[i] = regAcc;
            boolean[] pns = new boolean[fn.paramTypes.size()];
            Arrays.fill(pns, true);
            paramNeverStored[i] = pns;
            boolean pure = !fnAllocates[i] && !fn.name.equals("main");
            int nCode = fn.code.size();
            for (int pc = 0; pc < nCode; pc++) {
                FrameState st = states[pc];
                if (st == null) continue;
                Instruction ins = fn.code.get(pc);
                switch (ins.op) {
                    case STORE_LOCAL -> {
                        int idx = (int) ins.arg0;
                        if (idx >= 0 && idx < pns.length) pns[idx] = false;
                    }
                    case GET_FIELD, VEC_LEN -> {
                        int r = st.stack.get(st.stack.size() - 1).vtype().region();
                        if (r >= 0 && r < fn.numRegions) regAcc[r] = true;
                        else pure = false;
                    }
                    case SET_FIELD, VEC_GET_I64, VEC_GET_F64, VEC_GET_ELEM_REF -> {
                        int r = st.stack.get(st.stack.size() - 2).vtype().region();
                        if (r >= 0 && r < fn.numRegions) regAcc[r] = true;
                        else pure = false;
                    }
                    case VEC_SET_I64, VEC_SET_F64 -> {
                        int r = st.stack.get(st.stack.size() - 3).vtype().region();
                        if (r >= 0 && r < fn.numRegions) regAcc[r] = true;
                        else pure = false;
                    }
                    case MARK, RESET, ALLOC_STRUCT, ALLOC_STRUCT_RAW, COPY_STRUCT,
                         VEC_OPEN_I64, VEC_OPEN_F64, VEC_OPEN_STRUCT,
                         VEC_RESUME_I64, VEC_RESUME_F64, VEC_RESUME_STRUCT,
                         VEC_PUSH_I64, VEC_PUSH_F64, VEC_PUSH_STRUCT, VEC_EMPLACE_STRUCT, VEC_CLOSE,
                         STR_CONCAT, STR_LEN, STR_EQ, MAP_NEW, MAP_SET, MAP_GET, MAP_LEN, MAP_DELETE,
                         UNION_PACK, UNION_TAG, PRINT_I32, PRINT_I64, PRINT_F64, PRINT_BOOL, PRINT_STR, PRINT_VEC_I64 -> pure = false;
                    default -> {}
                }
            }
            fnHasFastAbi[i] = pure;
            allFnParamSrc.add(computeStackParamSrc(fn, states, pns));
        }

        // Fixed-point propagate accessed regions & pure fast-ABI eligibility across the call graph
        boolean changed;
        do {
            changed = false;
            for (int i = 0; i < n; i++) {
                FunctionDef fn = module.functions.get(i);
                for (int[] inv : fnInvokes.get(i)) {
                    Instruction ins = fn.code.get(inv[0]);
                    int cIdx = inv[1];
                    if (fnHasFastAbi[i] && !fnHasFastAbi[cIdx]) {
                        fnHasFastAbi[i] = false;
                        changed = true;
                    }
                    if (fnHasFastAbi[cIdx]) {
                        boolean[] cAcc = allFnRegionAccessed[cIdx];
                        for (int cr = 0; cr < cAcc.length; cr++) {
                            if (cAcc[cr] && cr < ins.regionMap.length) {
                                int mr = ins.regionMap[cr];
                                if (mr >= 0 && mr < fn.numRegions && !allFnRegionAccessed[i][mr]) {
                                    allFnRegionAccessed[i][mr] = true;
                                    changed = true;
                                }
                            }
                        }
                    }
                }
            }
        } while (changed);

        // Build accessedRegionList and hoistedVecParams for every function
        boolean[][] isHoistedVecParam = new boolean[n][];
        for (int i = 0; i < n; i++) {
            FunctionDef fn = module.functions.get(i);
            List<Integer> accList = new ArrayList<>();
            for (int r = 0; r < fn.numRegions; r++) {
                if (allFnRegionAccessed[i][r]) accList.add(r);
            }
            allFnAccessedRegionList.add(accList);

            boolean[] hvp = new boolean[fn.paramTypes.size()];
            isHoistedVecParam[i] = hvp;
            List<Integer> vecList = new ArrayList<>();
            for (int p = 0; p < fn.paramTypes.size(); p++) {
                ValueType pt = fn.paramTypes.get(p);
                if (paramNeverStored[i][p] && pt.isRefVec() && pt.region() >= 0
                        && pt.region() < fn.numRegions && allFnRegionAccessed[i][pt.region()]) {
                    vecList.add(p);
                    hvp[p] = true;
                }
            }
            allFnHoistedVecParams.add(vecList);
        }

        // Verify that every INVOKE inside a fnHasFastAbi function can pass all callee hoistedVecParams from its own hoistedVecParams
        do {
            changed = false;
            for (int i = 0; i < n; i++) {
                if (!fnHasFastAbi[i]) continue;
                int[][] psrc = allFnParamSrc.get(i);
                boolean[] callerHoisted = isHoistedVecParam[i];
                for (int[] inv : fnInvokes.get(i)) {
                    int pc = inv[0];
                    int cIdx = inv[1];
                    if (!fnHasFastAbi[cIdx]) {
                        fnHasFastAbi[i] = false;
                        changed = true;
                        break;
                    }
                    FunctionDef callee = module.functions.get(cIdx);
                    List<Integer> cVecs = allFnHoistedVecParams.get(cIdx);
                    if (!cVecs.isEmpty()) {
                        int[] src = psrc[pc];
                        int nCParams = callee.paramTypes.size();
                        if (src == null || src.length < nCParams) {
                            fnHasFastAbi[i] = false;
                            changed = true;
                            break;
                        }
                        int base = src.length - nCParams;
                        for (int cp : cVecs) {
                            int callerParam = src[base + cp];
                            if (callerParam < 0 || callerParam >= callerHoisted.length || !callerHoisted[callerParam]) {
                                fnHasFastAbi[i] = false;
                                changed = true;
                                break;
                            }
                        }
                        if (!fnHasFastAbi[i]) break;
                    }
                }
            }
        } while (changed);

        // Compute fast method names & descriptors
        for (int i = 0; i < n; i++) {
            if (!fnHasFastAbi[i]) continue;
            FunctionDef fn = module.functions.get(i);
            fnFastName[i] = "_gvm$" + fn.name + "$fast";
            StringBuilder fsb = new StringBuilder("(");
            for (ValueType pt : fn.paramTypes) fsb.append(gvmJvmType(pt));
            for (int ignored : allFnAccessedRegionList.get(i)) fsb.append(SEG_DESC);
            for (int ignored : allFnHoistedVecParams.get(i)) fsb.append("I");
            fsb.append(')');
            fsb.append(fn.returnTypes.isEmpty() ? "V" : gvmJvmType(fn.returnTypes.get(0)));
            fnFastDesc[i] = fsb.toString();
        }
    }

    public byte[] emitClassBytes() {
        List<FrameState[]> verifiedStates = Verifier.verifyModuleAndGetStates(module);
        LoopOptimizer.optimizeModule(module, verifiedStates);
        List<List<int[]>> fnInvokes = new ArrayList<>(module.functions.size());
        computeAllocatingFunctions(fnInvokes);
        computeFastAbis(verifiedStates, fnInvokes);
        String prefix = simpleName + "__";
        for (FunctionDef fn : module.functions) {
            if (fn.name.startsWith(prefix) && !fn.name.substring(prefix.length()).startsWith("init_")
                    && isArenaCreator(fn)) {
                hasManagedObjectApi = true;
                break;
            }
        }
        if (!module.stringPool.isEmpty()) emitClinit();
        if (hasManagedObjectApi) emitManagedObjectSupport();
        for (int i = 0; i < module.functions.size(); i++) {
            FunctionDef fn = module.functions.get(i);
            emitInternalFunction(fn, i);
            maybeEmitPublicBridge(fn, i);
        }

        int thisCls = cp.cls(className);
        int superCls = cp.cls("java/lang/Object");
        int managedIface = hasManagedObjectApi ? cp.cls(MANAGED_INTERNAL) : 0;
        int codeAttrName = cp.utf8("Code");
        int sourceFileAttrName = cp.utf8("SourceFile");
        int sourceFileName = cp.utf8(simpleName + ".jless");
        int strFieldName = module.stringPool.isEmpty() ? 0 : cp.utf8("_gvm$strings");
        int strFieldDesc = module.stringPool.isEmpty() ? 0 : cp.utf8("[J");
        int arenaFieldName = hasManagedObjectApi ? cp.utf8("_gvm$arena") : 0;
        int arenaFieldDesc = hasManagedObjectApi ? cp.utf8(ARENA_DESC) : 0;
        int handleFieldName = hasManagedObjectApi ? cp.utf8("_gvm$handle") : 0;
        int handleFieldDesc = hasManagedObjectApi ? cp.utf8("J") : 0;

        // Pre-intern all method name & desc UTF8s before serializing ConstantPool
        int[] mNameIdx = new int[methods.size()];
        int[] mDescIdx = new int[methods.size()];
        for (int i = 0; i < methods.size(); i++) {
            mNameIdx[i] = cp.utf8(methods.get(i).name());
            mDescIdx[i] = cp.utf8(methods.get(i).desc());
        }

        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(0xCAFEBABE);
            out.writeShort(0);
            out.writeShort(49);
            cp.writeTo(out);

            out.writeShort(ACC_PUBLIC | ACC_SUPER | ACC_FINAL);
            out.writeShort(thisCls);
            out.writeShort(superCls);
            if (hasManagedObjectApi) {
                out.writeShort(1);
                out.writeShort(managedIface);
            } else {
                out.writeShort(0);
            }

            int fieldCount = (module.stringPool.isEmpty() ? 0 : 1) + (hasManagedObjectApi ? 2 : 0);
            out.writeShort(fieldCount);
            if (!module.stringPool.isEmpty()) {
                out.writeShort(ACC_PRIVATE | ACC_STATIC | ACC_FINAL);
                out.writeShort(strFieldName);
                out.writeShort(strFieldDesc);
                out.writeShort(0);
            }
            if (hasManagedObjectApi) {
                out.writeShort(ACC_PRIVATE | ACC_FINAL);
                out.writeShort(arenaFieldName);
                out.writeShort(arenaFieldDesc);
                out.writeShort(0);

                out.writeShort(ACC_PRIVATE | ACC_FINAL);
                out.writeShort(handleFieldName);
                out.writeShort(handleFieldDesc);
                out.writeShort(0);
            }

            out.writeShort(methods.size());
            for (int i = 0; i < methods.size(); i++) {
                MethodRec m = methods.get(i);
                out.writeShort(m.access());
                out.writeShort(mNameIdx[i]);
                out.writeShort(mDescIdx[i]);
                out.writeShort(1); // 1 attribute: Code
                out.writeShort(codeAttrName);
                out.writeInt(12 + m.code().length + m.exceptions().size() * 8);
                out.writeShort(m.maxStack());
                out.writeShort(m.maxLocals());
                out.writeInt(m.code().length);
                out.write(m.code());
                out.writeShort(m.exceptions().size());
                for (ExcEntry ex : m.exceptions()) {
                    out.writeShort(ex.startPc());
                    out.writeShort(ex.endPc());
                    out.writeShort(ex.handlerPc());
                    out.writeShort(ex.catchType());
                }
                out.writeShort(0); // code attributes_count
            }

            out.writeShort(1); // class attributes_count: SourceFile
            out.writeShort(sourceFileAttrName);
            out.writeInt(2);
            out.writeShort(sourceFileName);
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private void emitManagedObjectSupport() {
        // private <init>(GvmArena arena, long handle)
        CodeBuf ctor = new CodeBuf(cp);
        ctor.varOp(OP_ALOAD, 0);
        ctor.invokespecial("java/lang/Object", "<init>", "()V");
        ctor.varOp(OP_ALOAD, 0);
        ctor.varOp(OP_ALOAD, 1);
        ctor.putfield(className, "_gvm$arena", ARENA_DESC);
        ctor.varOp(OP_ALOAD, 0);
        ctor.varOp(OP_LLOAD, 2);
        ctor.putfield(className, "_gvm$handle", "J");
        ctor.u1(OP_RETURN);
        methods.add(new MethodRec(ACC_PRIVATE, "<init>", "(" + ARENA_DESC + "J)V", ctor.toBytes(), 4, 4));

        // public long offHeapBytes()
        CodeBuf bytes = new CodeBuf(cp);
        bytes.varOp(OP_ALOAD, 0);
        bytes.getfield(className, "_gvm$arena", ARENA_DESC);
        bytes.invokevirtual(ARENA_INTERNAL, "usedBytes", "()J");
        bytes.u1(OP_LRETURN);
        methods.add(new MethodRec(ACC_PUBLIC, "offHeapBytes", "()J", bytes.toBytes(), 4, 1));

        // public String toString()
        CodeBuf ts = new CodeBuf(cp);
        ts.varOp(OP_ALOAD, 0);
        ts.getfield(className, "_gvm$arena", ARENA_DESC);
        ts.u1(OP_LDC_W);
        ts.u2(cp.string(simpleName));
        ts.invokestatic(RT_INTERNAL, "formatManaged", "(" + ARENA_DESC + "Ljava/lang/String;)Ljava/lang/String;");
        ts.u1(OP_ARETURN);
        methods.add(new MethodRec(ACC_PUBLIC, "toString", "()Ljava/lang/String;", ts.toBytes(), 4, 1));
    }

    private void emitClinit() {
        CodeBuf cb = new CodeBuf(cp);
        cb.pushInt(module.stringPool.size());
        cb.u1(OP_NEWARRAY);
        cb.u1(T_LONG);
        for (int i = 0; i < module.stringPool.size(); i++) {
            cb.u1(OP_DUP);
            cb.pushInt(i);
            cb.u1(OP_LDC_W);
            cb.u2(cp.string(module.stringPool.get(i)));
            cb.invokestatic(RT_INTERNAL, "internStaticString", "(Ljava/lang/String;)J");
            cb.u1(OP_LASTORE);
        }
        cb.putstatic(className, "_gvm$strings", "[J");
        cb.u1(OP_RETURN);
        methods.add(new MethodRec(ACC_STATIC, "<clinit>", "()V", cb.toBytes(), 6, 0));
    }

    private int[][] computeStackParamSrc(FunctionDef fn, FrameState[] states, boolean[] paramNeverStored) {
        int nParams = fn.paramTypes.size();
        int nCode = fn.code.size();
        int[][] res = new int[nCode][];
        int[] queue = new int[Math.max(16, nCode)];
        boolean[] inQueue = new boolean[nCode];
        int qHead = 0, qTail = 0, qSize = 0;
        res[0] = new int[0];
        queue[qTail++] = 0;
        inQueue[0] = true;
        qSize = 1;
        while (qSize > 0) {
            int pc = queue[qHead];
            if (++qHead == queue.length) qHead = 0;
            qSize--;
            inQueue[pc] = false;
            int[] cur = res[pc];
            Instruction ins = fn.code.get(pc);
            int[] next = cur;
            int pop = 0;
            int push = 0;
            int pushVal = -1;
            switch (ins.op) {
                case LOAD_LOCAL -> {
                    int idx = (int) ins.arg0;
                    push = 1;
                    pushVal = (idx < nParams && paramNeverStored[idx]) ? idx : -1;
                }
                case DUP -> {
                    push = 1;
                    pushVal = cur.length > 0 ? cur[cur.length - 1] : -1;
                }
                case PUSH_I32, PUSH_I64, PUSH_F64, PUSH_BOOL, PUSH_STR_LIT, ALLOC_STRUCT, ALLOC_STRUCT_RAW,
                     VEC_OPEN_I64, VEC_OPEN_F64, VEC_OPEN_STRUCT, MAP_NEW, VEC_EMPLACE_STRUCT -> push = 1;
                case POP, STORE_LOCAL, JMP_IF_FALSE, VEC_RESUME_I64, VEC_RESUME_F64, VEC_RESUME_STRUCT,
                     VEC_PUSH_I64, VEC_PUSH_F64, VEC_PUSH_STRUCT,
                     PRINT_I32, PRINT_I64, PRINT_F64, PRINT_BOOL, PRINT_STR, PRINT_VEC_I64, RET -> pop = 1;
                case I32_NEG, I32_TO_I64, I64_TO_I32, I32_TO_F64, F64_TO_I32,
                     NEG, NOT, FNEG, FSQRT, FSIN, FCOS, FABS, I64_TO_F64, F64_TO_I64, GET_FIELD, GET_SUBSTRUCT_REF,
                     VEC_LEN, STR_LEN, MAP_LEN, UNION_PACK, UNION_TAG, UNION_UNPACK -> { pop = 1; push = 1; }
                case I32_ADD, I32_SUB, I32_MUL, I32_DIV, I32_MOD, I32_BAND, I32_BOR, I32_BXOR,
                     I32_SHL, I32_SHR, I32_USHR, I32_EQ, I32_NEQ, I32_LT, I32_LE, I32_GT, I32_GE,
                     ADD, SUB, MUL, DIV, MOD, BAND, BOR, BXOR, SHL, SHR, USHR, EQ, NEQ, LT, LE, GT, GE, AND, OR,
                     FADD, FSUB, FMUL, FDIV, FEQ, FNEQ, FLT, FLE, FGT, FGE,
                     VEC_GET_I64, VEC_GET_F64, VEC_GET_ELEM_REF, STR_CONCAT, STR_EQ, MAP_GET -> { pop = 2; push = 1; }
                case SET_FIELD, COPY_STRUCT, MAP_DELETE -> pop = 2;
                case VEC_SET_I64, VEC_SET_F64, MAP_SET -> pop = 3;
                case INVOKE -> {
                    FunctionDef callee = module.functions.get((int) ins.arg0);
                    pop = callee.paramTypes.size();
                    push = callee.returnTypes.size();
                }
                case JMP, MARK, RESET, VEC_CLOSE, RET_VOID -> {}
            }
            if (pop != 0 || push != 0) {
                int keep = Math.max(0, cur.length - pop);
                next = new int[keep + push];
                System.arraycopy(cur, 0, next, 0, keep);
                for (int k = 0; k < push; k++) next[keep + k] = pushVal;
            }
            int s1 = -1, s2 = -1;
            if (ins.op == Op.JMP) {
                s1 = (int) ins.arg0;
            } else if (ins.op == Op.JMP_IF_FALSE) {
                s1 = pc + 1;
                s2 = (int) ins.arg0;
            } else if (ins.op != Op.RET && ins.op != Op.RET_VOID && pc + 1 < nCode) {
                s1 = pc + 1;
            }
            for (int k = 0; k < 2; k++) {
                int spc = (k == 0) ? s1 : s2;
                if (spc < 0 || spc >= nCode || states[spc] == null) continue;
                int[] prev = res[spc];
                if (prev == null) {
                    res[spc] = next;
                    if (!inQueue[spc]) {
                        queue[qTail] = spc;
                        if (++qTail == queue.length) qTail = 0;
                        qSize++;
                        inQueue[spc] = true;
                    }
                } else {
                    boolean changed = false;
                    int len = Math.min(prev.length, next.length);
                    int[] merged = prev;
                    for (int j = 0; j < len; j++) {
                        if (prev[j] != next[j] && prev[j] != -1) {
                            if (merged == prev) merged = Arrays.copyOf(prev, prev.length);
                            merged[j] = -1;
                            changed = true;
                        }
                    }
                    if (changed) {
                        res[spc] = merged;
                        if (!inQueue[spc]) {
                            queue[qTail] = spc;
                            if (++qTail == queue.length) qTail = 0;
                            qSize++;
                            inQueue[spc] = true;
                        }
                    }
                }
            }
        }
        return res;
    }

    private void emitInternalFunction(FunctionDef fn, int fnIdx) {
        FrameState[] states = allFnStates.get(fnIdx);
        boolean thisFnAllocates = fnAllocates[fnIdx];
        int nParams = fn.paramTypes.size();
        int[] localJvmSlot = new int[fn.localTypes.size()];
        int paramSlotCursor = 0;
        for (int p = 0; p < nParams; p++) {
            localJvmSlot[p] = paramSlotCursor;
            paramSlotCursor += gvmJvmSlotSize(fn.paramTypes.get(p));
        }
        int regionBaseSlot = paramSlotCursor;
        int rtSlot = regionBaseSlot + fn.numRegions;

        // Optimization #5 & #6: Hoisted ByteBuffer + int vecLen & generalized $fast ABI for all pure non-allocating helpers
        int[][] paramSrcMap = allFnParamSrc.get(fnIdx);
        List<Integer> accessedRegionList = allFnAccessedRegionList.get(fnIdx);
        List<Integer> hoistedVecParamList = allFnHoistedVecParams.get(fnIdx);
        boolean emitSelfRecFast = fnHasFastAbi[fnIdx];

        int nCode = fn.code.size();
        boolean[] isJumpTarget = new boolean[nCode];
        int[] maxMarkDepth = new int[fn.numRegions];
        boolean[] regionCanGrowVec = new boolean[fn.numRegions];
        boolean hasHoistedSetField = false;
        int maxGvmStack = 0;

        for (int i = 0; i < nCode; i++) {
            Instruction ins = fn.code.get(i);
            if (ins.op == Op.JMP || ins.op == Op.JMP_IF_FALSE) {
                int t = (int) ins.arg0;
                if (t >= 0 && t < nCode) isJumpTarget[t] = true;
            } else if (ins.op == Op.VEC_RESUME_I64 || ins.op == Op.VEC_RESUME_F64 || ins.op == Op.VEC_RESUME_STRUCT) {
                int r = (int) ins.arg0;
                if (r >= 0 && r < fn.numRegions) regionCanGrowVec[r] = true;
            } else if (ins.op == Op.INVOKE && fnAllocates[(int) ins.arg0]) {
                for (int cr : ins.regionMap) {
                    if (cr >= 0 && cr < fn.numRegions) regionCanGrowVec[cr] = true;
                }
            } else if (ins.op == Op.SET_FIELD) {
                hasHoistedSetField = true;
            }
            FrameState fs = states[i];
            if (fs != null) {
                if (fs.stack.size() > maxGvmStack) maxGvmStack = fs.stack.size();
                if (!emitSelfRecFast) {
                    for (int r = 0; r < fn.numRegions; r++) {
                        if (fs.markDepths[r] > maxMarkDepth[r]) maxMarkDepth[r] = fs.markDepths[r];
                    }
                }
            }
        }

        int[] segSlot = new int[fn.numRegions];
        Arrays.fill(segSlot, -1);
        int[] vecLenSlot = new int[nParams];
        Arrays.fill(vecLenSlot, -1);
        int[][] markSlot = new int[fn.numRegions][];

        int totalLocals;
        int scratchValSlot = -1;
        String fastName = fnFastName[fnIdx];
        String fastDesc = fnFastDesc[fnIdx];

        if (emitSelfRecFast) {
            int slot = paramSlotCursor;
            for (int r : accessedRegionList) {
                segSlot[r] = slot++;
            }
            for (int p : hoistedVecParamList) {
                vecLenSlot[p] = slot++;
            }
            for (int l = nParams; l < fn.localTypes.size(); l++) {
                localJvmSlot[l] = slot;
                slot += gvmJvmSlotSize(fn.localTypes.get(l));
            }
            if (hasHoistedSetField) {
                scratchValSlot = slot;
                slot += 2;
            }
            totalLocals = slot;

            // Emit tiny entry stub `_gvm$fn` that loads hoisted ByteBuffers & int vecLens ONCE and delegates to `$fast`
            CodeBuf stub = new CodeBuf(cp);
            int stubNext = rtSlot + 1;
            int[] stubSegSlots = new int[fn.numRegions];
            Arrays.fill(stubSegSlots, -1);
            for (int r : accessedRegionList) {
                stubSegSlots[r] = stubNext++;
                stub.varOp(OP_ALOAD, rtSlot);
                stub.getfield(RT_INTERNAL, "stacks", SEG_ARR_DESC);
                stub.varOp(OP_ILOAD, regionBaseSlot + r);
                stub.u1(OP_AALOAD);
                stub.varOp(OP_ASTORE, stubSegSlots[r]);
            }
            for (int p = 0; p < nParams; p++) {
                TypeKind pk = fn.paramTypes.get(p).kind();
                stub.varOp(pk == TypeKind.I32 ? OP_ILOAD : (pk == TypeKind.F64 ? OP_DLOAD : OP_LLOAD), localJvmSlot[p]);
            }
            for (int r : accessedRegionList) {
                stub.varOp(OP_ALOAD, stubSegSlots[r]);
            }
            for (int p : hoistedVecParamList) {
                int r = fn.paramTypes.get(p).region();
                stub.varOp(OP_ALOAD, stubSegSlots[r]);
                stub.varOp(OP_LLOAD, localJvmSlot[p]);
                stub.u1(OP_L2I);
                stub.invokevirtual("java/nio/ByteBuffer", "getLong", "(I)J");
                stub.u1(OP_L2I);
            }
            stub.invokestatic(className, fastName, fastDesc);
            if (fn.returnTypes.isEmpty()) stub.u1(OP_RETURN);
            else {
                TypeKind rk = fn.returnTypes.get(0).kind();
                stub.u1(rk == TypeKind.I32 ? OP_IRETURN : (rk == TypeKind.F64 ? OP_DRETURN : OP_LRETURN));
            }
            methods.add(new MethodRec(
                    ACC_PUBLIC | ACC_STATIC,
                    "_gvm$" + fn.name,
                    fnInternalDesc[fnIdx],
                    stub.toBytes(),
                    Math.max(16, paramSlotCursor + accessedRegionList.size() + hoistedVecParamList.size() + 6),
                    stubNext + 2
            ));
        } else {
            int slot = rtSlot + 1;
            for (int l = nParams; l < fn.localTypes.size(); l++) {
                localJvmSlot[l] = slot;
                slot += gvmJvmSlotSize(fn.localTypes.get(l));
            }
            for (int r : accessedRegionList) {
                segSlot[r] = slot++;
            }
            for (int p : hoistedVecParamList) {
                vecLenSlot[p] = slot++;
            }
            if (hasHoistedSetField) {
                scratchValSlot = slot;
                slot += 2;
            }
            for (int r = 0; r < fn.numRegions; r++) {
                if (maxMarkDepth[r] > 0) {
                    markSlot[r] = new int[maxMarkDepth[r]];
                    for (int d = 0; d < maxMarkDepth[r]; d++) {
                        markSlot[r][d] = slot;
                        slot += 2;
                    }
                }
            }
            totalLocals = slot;
        }

        int maxJvmStack = Math.max(16, maxGvmStack * 2 + 24);

        boolean[] regionGuaranteedInit = new boolean[fn.numRegions];
        if (fn.arenaRegion >= 0 && fn.arenaRegion < fn.numRegions) {
            regionGuaranteedInit[fn.arenaRegion] = true;
        }
        for (ValueType pt : fn.paramTypes) {
            if (pt.isRef() && pt.region() >= 0 && pt.region() < fn.numRegions) {
                regionGuaranteedInit[pt.region()] = true;
            }
        }

        CodeBuf cb = new CodeBuf(cp);
        if (!emitSelfRecFast) {
            // Load hoisted ByteBuffer locals once at function entry
            for (int r : accessedRegionList) {
                if (!thisFnAllocates || regionGuaranteedInit[r]) {
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.getfield(RT_INTERNAL, "stacks", SEG_ARR_DESC);
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.u1(OP_AALOAD);
                    cb.varOp(OP_ASTORE, segSlot[r]);
                } else {
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "stackSeg", DESC_RT_I_SEG);
                    cb.varOp(OP_ASTORE, segSlot[r]);
                }
            }
            // Hoist immutable vector lengths (int) once at function entry
            for (int p : hoistedVecParamList) {
                int r = fn.paramTypes.get(p).region();
                cb.varOp(OP_ALOAD, segSlot[r]);
                cb.varOp(OP_LLOAD, localJvmSlot[p]);
                cb.u1(OP_L2I);
                cb.invokevirtual("java/nio/ByteBuffer", "getLong", "(I)J");
                cb.u1(OP_L2I);
                cb.varOp(OP_ISTORE, vecLenSlot[p]);
            }
        }

        int[] pcOffsets = new int[nCode];
        List<int[]> patchSites4 = new ArrayList<>();
        List<int[]> patchSites2 = new ArrayList<>();

        int pc = 0;
        while (pc < nCode) {
            Instruction ins = fn.code.get(pc);
            pcOffsets[pc] = cb.pos();
            FrameState st = states[pc];
            if (st == null) { pc++; continue; }
            int[] srcStack = paramSrcMap[pc];

            // Optimization #3d: Peephole fusion of I32 LOAD_LOCAL + PUSH_I32 k + I32_ADD/SUB + STORE_LOCAL -> IINC (3 bytes!)
            if (ins.op == Op.LOAD_LOCAL
                    && pc + 3 < nCode
                    && !isJumpTarget[pc + 1]
                    && !isJumpTarget[pc + 2]
                    && !isJumpTarget[pc + 3]) {
                Instruction i1 = fn.code.get(pc + 1);
                Instruction i2 = fn.code.get(pc + 2);
                Instruction i3 = fn.code.get(pc + 3);
                int lidx = (int) ins.arg0;
                if (i1.op == Op.PUSH_I32
                        && (i2.op == Op.I32_ADD || i2.op == Op.I32_SUB)
                        && i3.op == Op.STORE_LOCAL && (int) i3.arg0 == lidx
                        && fn.localTypes.get(lidx).kind() == TypeKind.I32
                        && localJvmSlot[lidx] <= 255) {
                    long delta = i2.op == Op.I32_ADD ? i1.arg0 : -i1.arg0;
                    if (delta >= -128 && delta <= 127) {
                        cb.u1(OP_IINC);
                        cb.u1(localJvmSlot[lidx]);
                        cb.u1((int) (delta & 0xFF));
                        pc += 4;
                        continue;
                    }
                }
            }

            // Optimization #3a: Peephole fusion of VEC_GET_ELEM_REF + GET_FIELD (using hoisted ByteBuffer & int vecLen)
            if (ins.op == Op.VEC_GET_ELEM_REF
                    && pc + 1 < nCode
                    && !isJumpTarget[pc + 1]
                    && fn.code.get(pc + 1).op == Op.GET_FIELD) {
                Instruction nxt = fn.code.get(pc + 1);
                StructDef sd = module.structs.get((int) ins.arg0);
                ValueType ft = sd.fields.get((int) nxt.arg0).vtype;
                ValueType vecVt = st.stack.get(st.stack.size() - 2).vtype();
                boolean idxIsInt = st.stack.get(st.stack.size() - 1).vtype().kind() == TypeKind.I32;
                int r = vecVt.region();
                int vecParam = (srcStack != null && srcStack.length >= 2) ? srcStack[srcStack.length - 2] : -1;
                if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                    if (!emitSelfRecFast && st.openVecs[r] != null) {
                        cb.varOp(OP_ILOAD, regionBaseSlot + r);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                        if (regionCanGrowVec[r]) {
                            reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                        }
                    }
                    cb.pushInt(sd.byteSize);
                    cb.pushInt(nxt.arg1);
                    cb.varOp(OP_ALOAD, segSlot[r]);
                    if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                        if (idxIsInt) {
                            cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                            if (ft.kind() == TypeKind.F64) cb.invokestatic(RT_INTERNAL, "vecGetStructFieldF64LenInt", DESC_LEN_JIII_D);
                            else cb.invokestatic(RT_INTERNAL, "vecGetStructFieldLenInt", DESC_LEN_JIII_J);
                        } else {
                            cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                            if (ft.kind() == TypeKind.F64) cb.invokestatic(RT_INTERNAL, "vecGetStructFieldF64Len", DESC_LEN_JJII_D);
                            else cb.invokestatic(RT_INTERNAL, "vecGetStructFieldLen", DESC_LEN_JJII_J);
                        }
                    } else if (idxIsInt) {
                        if (ft.kind() == TypeKind.F64) cb.invokestatic(RT_INTERNAL, "vecGetStructFieldF64SegInt", DESC_SEG_JIII_D);
                        else cb.invokestatic(RT_INTERNAL, "vecGetStructFieldSegInt", DESC_SEG_JIII_J);
                    } else if (ft.kind() == TypeKind.F64) {
                        cb.invokestatic(RT_INTERNAL, "vecGetStructFieldF64Seg", DESC_SEG_JJII_D);
                    } else {
                        cb.invokestatic(RT_INTERNAL, "vecGetStructFieldSeg", DESC_SEG_JJII_J);
                    }
                    pc += 2;
                    continue;
                }
            }

            // Optimization #3b: Peephole fusion of VEC_GET_ELEM_REF + simple value push + SET_FIELD
            if (ins.op == Op.VEC_GET_ELEM_REF
                    && pc + 2 < nCode
                    && !isJumpTarget[pc + 1]
                    && !isJumpTarget[pc + 2]
                    && fn.code.get(pc + 2).op == Op.SET_FIELD) {
                Instruction valIns = fn.code.get(pc + 1);
                if (valIns.op == Op.PUSH_I64 || valIns.op == Op.PUSH_F64 || valIns.op == Op.PUSH_BOOL || valIns.op == Op.LOAD_LOCAL) {
                    boolean canFuseVal = valIns.op != Op.LOAD_LOCAL || fn.localTypes.get((int) valIns.arg0).kind() != TypeKind.I32;
                    Instruction setIns = fn.code.get(pc + 2);
                    StructDef sd = module.structs.get((int) ins.arg0);
                    ValueType vecVt = st.stack.get(st.stack.size() - 2).vtype();
                    boolean idxIsInt = st.stack.get(st.stack.size() - 1).vtype().kind() == TypeKind.I32;
                    int r = vecVt.region();
                    int vecParam = (srcStack != null && srcStack.length >= 2) ? srcStack[srcStack.length - 2] : -1;
                    if (canFuseVal && r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        if (!emitSelfRecFast && st.openVecs[r] != null) {
                            cb.varOp(OP_ILOAD, regionBaseSlot + r);
                            cb.varOp(OP_ALOAD, rtSlot);
                            cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                            if (regionCanGrowVec[r]) {
                                reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                            }
                        }
                        boolean isF64 = false;
                        switch (valIns.op) {
                            case PUSH_I64 -> cb.pushLong(valIns.arg0);
                            case PUSH_F64 -> { cb.pushDouble(Double.longBitsToDouble(valIns.arg0)); isF64 = true; }
                            case PUSH_BOOL -> cb.pushLong(valIns.arg0 != 0 ? 1L : 0L);
                            case LOAD_LOCAL -> {
                                int lidx = (int) valIns.arg0;
                                int lslot = localJvmSlot[lidx];
                                isF64 = fn.localTypes.get(lidx).kind() == TypeKind.F64;
                                cb.varOp(isF64 ? OP_DLOAD : OP_LLOAD, lslot);
                            }
                            default -> {}
                        }
                        cb.pushInt(sd.byteSize);
                        cb.pushInt(setIns.arg1);
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                            if (idxIsInt) {
                                cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                                if (isF64) cb.invokestatic(RT_INTERNAL, "vecSetStructFieldF64LenInt", DESC_LEN_JIDII_V);
                                else cb.invokestatic(RT_INTERNAL, "vecSetStructFieldLenInt", DESC_LEN_JIJII_V);
                            } else {
                                cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                                if (isF64) cb.invokestatic(RT_INTERNAL, "vecSetStructFieldF64Len", DESC_LEN_JJDII_V);
                                else cb.invokestatic(RT_INTERNAL, "vecSetStructFieldLen", DESC_LEN_JJJII_V);
                            }
                        } else if (idxIsInt) {
                            if (isF64) cb.invokestatic(RT_INTERNAL, "vecSetStructFieldF64SegInt", DESC_SEG_JIDII_V);
                            else cb.invokestatic(RT_INTERNAL, "vecSetStructFieldSegInt", DESC_SEG_JIJII_V);
                        } else if (isF64) {
                            cb.invokestatic(RT_INTERNAL, "vecSetStructFieldF64Seg", DESC_SEG_JJDII_V);
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecSetStructFieldSeg", DESC_SEG_JJJII_V);
                        }
                        pc += 3;
                        continue;
                    }
                }
            }

            // Optimization #3c-1: Fuse F{EQ..GE} + NOT + JMP_IF_FALSE directly into NaN-exact DCMP + direct branch
            if (pc + 2 < nCode
                    && !isJumpTarget[pc + 1]
                    && !isJumpTarget[pc + 2]
                    && fn.code.get(pc + 1).op == Op.NOT
                    && fn.code.get(pc + 2).op == Op.JMP_IF_FALSE) {
                int targetPc = (int) fn.code.get(pc + 2).arg0;
                int cmpOp = -1;
                int trueBranch = -1;
                switch (ins.op) {
                    case FEQ -> { cmpOp = OP_DCMPG; trueBranch = OP_IFEQ; }
                    case FNEQ -> { cmpOp = OP_DCMPL; trueBranch = OP_IFNE; }
                    case FLT -> { cmpOp = OP_DCMPG; trueBranch = OP_IFLT; }
                    case FLE -> { cmpOp = OP_DCMPG; trueBranch = OP_IFLE; }
                    case FGT -> { cmpOp = OP_DCMPL; trueBranch = OP_IFGT; }
                    case FGE -> { cmpOp = OP_DCMPL; trueBranch = OP_IFGE; }
                    default -> {}
                }
                if (cmpOp >= 0) {
                    cb.u1(cmpOp);
                    int site = cb.pos();
                    cb.u1(trueBranch);
                    cb.i2(0);
                    patchSites2.add(new int[]{site, targetPc});
                    pc += 3;
                    continue;
                }
            }

            // Optimization #3c-2: Fuse NOT + JMP_IF_FALSE directly into LCONST_0 + LCMP + IFNE (zero 0L/1L materialization)
            if (ins.op == Op.NOT
                    && pc + 1 < nCode
                    && !isJumpTarget[pc + 1]
                    && fn.code.get(pc + 1).op == Op.JMP_IF_FALSE) {
                int targetPc = (int) fn.code.get(pc + 1).arg0;
                cb.u1(OP_LCONST_0);
                cb.u1(OP_LCMP);
                int site = cb.pos();
                cb.u1(OP_IFNE);
                cb.i2(0);
                patchSites2.add(new int[]{site, targetPc});
                pc += 2;
                continue;
            }

            // Optimization #3c: Fuse compare + JMP_IF_FALSE directly into IF_ICMPxx (3B!) or LCMP/DCMP + IFxx (4B!)
            if (pc + 1 < nCode
                    && !isJumpTarget[pc + 1]
                    && fn.code.get(pc + 1).op == Op.JMP_IF_FALSE) {
                int targetPc = (int) fn.code.get(pc + 1).arg0;
                int intInvBranch = switch (ins.op) {
                    case I32_EQ -> OP_IF_ICMPNE;
                    case I32_NEQ -> OP_IF_ICMPEQ;
                    case I32_LT -> OP_IF_ICMPGE;
                    case I32_LE -> OP_IF_ICMPGT;
                    case I32_GT -> OP_IF_ICMPLE;
                    case I32_GE -> OP_IF_ICMPLT;
                    default -> -1;
                };
                if (intInvBranch >= 0) {
                    int site = cb.pos();
                    cb.u1(intInvBranch);
                    cb.i2(0);
                    patchSites2.add(new int[]{site, targetPc});
                    pc += 2;
                    continue;
                }
                int cmpOp = -1;
                int invBranch = -1;
                switch (ins.op) {
                    case EQ -> { cmpOp = OP_LCMP; invBranch = OP_IFNE; }
                    case NEQ -> { cmpOp = OP_LCMP; invBranch = OP_IFEQ; }
                    case LT -> { cmpOp = OP_LCMP; invBranch = OP_IFGE; }
                    case LE -> { cmpOp = OP_LCMP; invBranch = OP_IFGT; }
                    case GT -> { cmpOp = OP_LCMP; invBranch = OP_IFLE; }
                    case GE -> { cmpOp = OP_LCMP; invBranch = OP_IFLT; }
                    case FEQ -> { cmpOp = OP_DCMPG; invBranch = OP_IFNE; }
                    case FNEQ -> { cmpOp = OP_DCMPL; invBranch = OP_IFEQ; }
                    case FLT -> { cmpOp = OP_DCMPG; invBranch = OP_IFGE; }
                    case FLE -> { cmpOp = OP_DCMPG; invBranch = OP_IFGT; }
                    case FGT -> { cmpOp = OP_DCMPL; invBranch = OP_IFLE; }
                    case FGE -> { cmpOp = OP_DCMPL; invBranch = OP_IFLT; }
                    default -> {}
                }
                if (cmpOp >= 0) {
                    cb.u1(cmpOp);
                    int site = cb.pos();
                    cb.u1(invBranch);
                    cb.i2(0);
                    patchSites2.add(new int[]{site, targetPc});
                    pc += 2;
                    continue;
                }
            }

            switch (ins.op) {
                case PUSH_I32 -> cb.pushInt((int) ins.arg0);
                case PUSH_I64 -> cb.pushLong(ins.arg0);
                case PUSH_F64 -> cb.pushDouble(Double.longBitsToDouble(ins.arg0));
                case PUSH_BOOL -> cb.pushLong(ins.arg0 != 0 ? 1L : 0L);
                case POP -> {
                    TypeKind tk = st.stack.get(st.stack.size() - 1).vtype().kind();
                    cb.u1(tk == TypeKind.I32 ? OP_POP : OP_POP2);
                }
                case DUP -> {
                    TypeKind tk = st.stack.get(st.stack.size() - 1).vtype().kind();
                    cb.u1(tk == TypeKind.I32 ? OP_DUP : OP_DUP2);
                }
                case LOAD_LOCAL -> {
                    int idx = (int) ins.arg0;
                    int slot = localJvmSlot[idx];
                    TypeKind lk = fn.localTypes.get(idx).kind();
                    cb.varOp(lk == TypeKind.I32 ? OP_ILOAD : (lk == TypeKind.F64 ? OP_DLOAD : OP_LLOAD), slot);
                }
                case STORE_LOCAL -> {
                    int idx = (int) ins.arg0;
                    int slot = localJvmSlot[idx];
                    TypeKind lk = fn.localTypes.get(idx).kind();
                    cb.varOp(lk == TypeKind.I32 ? OP_ISTORE : (lk == TypeKind.F64 ? OP_DSTORE : OP_LSTORE), slot);
                }
                case I32_ADD -> cb.u1(OP_IADD);
                case I32_SUB -> cb.u1(OP_ISUB);
                case I32_MUL -> cb.u1(OP_IMUL);
                case I32_DIV -> cb.u1(OP_IDIV);
                case I32_MOD -> cb.u1(OP_IREM);
                case I32_NEG -> cb.u1(OP_INEG);
                case I32_BAND -> cb.u1(OP_IAND);
                case I32_BOR -> cb.u1(OP_IOR);
                case I32_BXOR -> cb.u1(OP_IXOR);
                case I32_SHL -> cb.u1(OP_ISHL);
                case I32_SHR -> cb.u1(OP_ISHR);
                case I32_USHR -> cb.u1(OP_IUSHR);
                case I32_EQ -> cb.emitIntCmpToLong(OP_IF_ICMPEQ);
                case I32_NEQ -> cb.emitIntCmpToLong(OP_IF_ICMPNE);
                case I32_LT -> cb.emitIntCmpToLong(OP_IF_ICMPLT);
                case I32_LE -> cb.emitIntCmpToLong(OP_IF_ICMPLE);
                case I32_GT -> cb.emitIntCmpToLong(OP_IF_ICMPGT);
                case I32_GE -> cb.emitIntCmpToLong(OP_IF_ICMPGE);
                case I32_TO_I64 -> cb.u1(OP_I2L);
                case I64_TO_I32 -> cb.u1(OP_L2I);
                case I32_TO_F64 -> cb.u1(OP_I2D);
                case F64_TO_I32 -> cb.u1(OP_D2I);
                case ADD -> cb.u1(OP_LADD);
                case SUB -> cb.u1(OP_LSUB);
                case MUL -> cb.u1(OP_LMUL);
                case DIV -> cb.u1(OP_LDIV);
                case MOD -> {
                    boolean constDiv = pc > 0 && !isJumpTarget[pc] && fn.code.get(pc - 1).op == Op.PUSH_I64;
                    if (constDiv) cb.u1(OP_LREM);
                    else cb.invokestatic(RT_INTERNAL, "remI64", "(JJ)J");
                }
                case NEG -> cb.u1(OP_LNEG);
                case BAND -> cb.u1(OP_LAND);
                case BOR -> cb.u1(OP_LOR);
                case BXOR -> cb.u1(OP_LXOR);
                case SHL -> { cb.u1(OP_L2I); cb.u1(OP_LSHL); }
                case SHR -> { cb.u1(OP_L2I); cb.u1(OP_LSHR); }
                case USHR -> { cb.u1(OP_L2I); cb.u1(OP_LUSHR); }
                case EQ -> cb.emitCmpToLong(OP_LCMP, OP_IFEQ);
                case NEQ -> cb.emitCmpToLong(OP_LCMP, OP_IFNE);
                case LT -> cb.emitCmpToLong(OP_LCMP, OP_IFLT);
                case LE -> cb.emitCmpToLong(OP_LCMP, OP_IFLE);
                case GT -> cb.emitCmpToLong(OP_LCMP, OP_IFGT);
                case GE -> cb.emitCmpToLong(OP_LCMP, OP_IFGE);
                case NOT -> { cb.u1(OP_LCONST_0); cb.emitCmpToLong(OP_LCMP, OP_IFEQ); }
                case AND -> cb.u1(OP_LAND);
                case OR -> cb.u1(OP_LOR);
                case FADD -> cb.u1(OP_DADD);
                case FSUB -> cb.u1(OP_DSUB);
                case FMUL -> cb.u1(OP_DMUL);
                case FDIV -> cb.u1(OP_DDIV);
                case FNEG -> cb.u1(OP_DNEG);
                case FSQRT -> cb.invokestatic("java/lang/Math", "sqrt", "(D)D");
                case FSIN -> cb.invokestatic("java/lang/Math", "sin", "(D)D");
                case FCOS -> cb.invokestatic("java/lang/Math", "cos", "(D)D");
                case FABS -> cb.invokestatic("java/lang/Math", "abs", "(D)D");
                case FEQ -> cb.emitCmpToLong(OP_DCMPG, OP_IFEQ);
                case FNEQ -> cb.emitCmpToLong(OP_DCMPL, OP_IFNE);
                case FLT -> cb.emitCmpToLong(OP_DCMPG, OP_IFLT);
                case FLE -> cb.emitCmpToLong(OP_DCMPG, OP_IFLE);
                case FGT -> cb.emitCmpToLong(OP_DCMPL, OP_IFGT);
                case FGE -> cb.emitCmpToLong(OP_DCMPL, OP_IFGE);
                case I64_TO_F64 -> cb.u1(OP_L2D);
                case F64_TO_I64 -> cb.u1(OP_D2L);
                case JMP -> {
                    int site = cb.pos();
                    cb.u1(OP_GOTO);
                    cb.i2(0);
                    patchSites2.add(new int[]{site, (int) ins.arg0});
                }
                case JMP_IF_FALSE -> {
                    cb.u1(OP_LCONST_0);
                    cb.u1(OP_LCMP);
                    int site = cb.pos();
                    cb.u1(OP_IFEQ);
                    cb.i2(0);
                    patchSites2.add(new int[]{site, (int) ins.arg0});
                }
                case MARK -> {
                    int r = (int) ins.arg0;
                    int d = st.markDepths[r];
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.getfield(RT_INTERNAL, "sp", "[J");
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.u1(OP_LALOAD);
                    cb.varOp(OP_LSTORE, markSlot[r][d]);
                }
                case RESET -> {
                    int r = (int) ins.arg0;
                    int d = st.markDepths[r] - 1;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.varOp(OP_LLOAD, markSlot[r][d]);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "resetTo", DESC_RT_IJ_V);
                }
                case ALLOC_STRUCT -> {
                    int r = (int) ins.arg0;
                    int sz = module.structs.get(ins.arg1).byteSize;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "allocStruct", DESC_RT_II_J);
                    reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, false);
                }
                case ALLOC_STRUCT_RAW -> {
                    int r = (int) ins.arg0;
                    int sz = module.structs.get(ins.arg1).byteSize;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "allocStructRaw", DESC_RT_II_J);
                    reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, false);
                }
                case GET_FIELD -> {
                    ValueType refVt = st.stack.get(st.stack.size() - 1).vtype();
                    ValueType ft = module.structs.get(refVt.structIdx()).fields.get((int) ins.arg0).vtype;
                    int r = refVt.region();
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.u1(OP_L2I);
                        if (ins.arg1 != 0) {
                            cb.pushInt(ins.arg1);
                            cb.u1(OP_IADD);
                        }
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        cb.u1(OP_SWAP);
                        if (ft.kind() == TypeKind.F64) cb.invokevirtual("java/nio/ByteBuffer", "getDouble", "(I)D");
                        else cb.invokevirtual("java/nio/ByteBuffer", "getLong", "(I)J");
                    } else {
                        cb.pushInt(ins.arg1);
                        cb.varOp(OP_ALOAD, rtSlot);
                        if (ft.kind() == TypeKind.F64) cb.invokestatic(RT_INTERNAL, "getFieldF64", DESC_RT_JI_D);
                        else cb.invokestatic(RT_INTERNAL, "getField", DESC_RT_JI_J);
                    }
                }
                case SET_FIELD -> {
                    ValueType refVt = st.stack.get(st.stack.size() - 2).vtype();
                    ValueType valVt = st.stack.get(st.stack.size() - 1).vtype();
                    int r = refVt.region();
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        boolean isF64 = valVt.kind() == TypeKind.F64;
                        cb.varOp(isF64 ? OP_DSTORE : OP_LSTORE, scratchValSlot);
                        cb.u1(OP_L2I);
                        if (ins.arg1 != 0) {
                            cb.pushInt(ins.arg1);
                            cb.u1(OP_IADD);
                        }
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        cb.u1(OP_SWAP);
                        cb.varOp(isF64 ? OP_DLOAD : OP_LLOAD, scratchValSlot);
                        if (isF64) cb.invokevirtual("java/nio/ByteBuffer", "putDouble", DESC_BB_PUT_DOUBLE);
                        else cb.invokevirtual("java/nio/ByteBuffer", "putLong", DESC_BB_PUT_LONG);
                        cb.u1(OP_POP);
                    } else {
                        cb.pushInt(ins.arg1);
                        cb.varOp(OP_ALOAD, rtSlot);
                        if (valVt.kind() == TypeKind.F64) cb.invokestatic(RT_INTERNAL, "setFieldF64", DESC_RT_JDI_V);
                        else cb.invokestatic(RT_INTERNAL, "setField", DESC_RT_JJI_V);
                    }
                }
                case GET_SUBSTRUCT_REF -> {
                    if (ins.arg1 != 0) { cb.pushLong(ins.arg1); cb.u1(OP_LADD); }
                }
                case COPY_STRUCT -> {
                    int sz = module.structs.get((int) ins.arg0).byteSize;
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "copyStruct", DESC_RT_JJI_V);
                }
                case VEC_OPEN_I64, VEC_OPEN_F64, VEC_OPEN_STRUCT -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecOpen", DESC_RT_I_J);
                    reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, false);
                }
                case VEC_RESUME_I64, VEC_RESUME_F64 -> {
                    cb.varOp(OP_ILOAD, regionBaseSlot + (int) ins.arg0);
                    cb.pushInt(8);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecResume", DESC_RT_JII_V);
                }
                case VEC_RESUME_STRUCT -> {
                    int sz = module.structs.get(ins.arg1).byteSize;
                    cb.varOp(OP_ILOAD, regionBaseSlot + (int) ins.arg0);
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecResume", DESC_RT_JII_V);
                }
                case VEC_PUSH_I64 -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecPushI64NoFlush", DESC_RT_JI_V);
                    reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, false);
                }
                case VEC_PUSH_F64 -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecPushF64NoFlush", DESC_RT_DI_V);
                    reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, false);
                }
                case VEC_PUSH_STRUCT -> {
                    int r = (int) ins.arg0;
                    int sz = module.structs.get(ins.arg1).byteSize;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecPushStructNoFlush", DESC_RT_JII_V);
                    reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, false);
                }
                case VEC_EMPLACE_STRUCT -> {
                    int r = (int) ins.arg0;
                    int sz = module.structs.get(ins.arg1).byteSize;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecEmplaceStructNoFlush", DESC_RT_II_J);
                    reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, false);
                }
                case VEC_CLOSE -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecClose", DESC_RT_I_V);
                    if (regionCanGrowVec[r]) {
                        reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                    }
                }
                case VEC_LEN -> {
                    int r = st.stack.get(st.stack.size() - 1).vtype().region();
                    if (!emitSelfRecFast && r >= 0 && r < fn.numRegions && st.openVecs[r] != null) {
                        cb.varOp(OP_ILOAD, regionBaseSlot + r);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                        if (regionCanGrowVec[r]) {
                            reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                        }
                    }
                    int vecParam = (srcStack != null && srcStack.length >= 1) ? srcStack[srcStack.length - 1] : -1;
                    if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                        cb.u1(OP_POP2);
                        cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                        cb.u1(OP_I2L);
                    } else if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.u1(OP_L2I);
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        cb.u1(OP_SWAP);
                        cb.invokevirtual("java/nio/ByteBuffer", "getLong", "(I)J");
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecLen", DESC_RT_J_J);
                    }
                }
                case VEC_GET_I64 -> {
                    int r = st.stack.get(st.stack.size() - 2).vtype().region();
                    if (!emitSelfRecFast && r >= 0 && r < fn.numRegions && st.openVecs[r] != null) {
                        cb.varOp(OP_ILOAD, regionBaseSlot + r);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                        if (regionCanGrowVec[r]) {
                            reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                        }
                    }
                    boolean idxIsInt = st.stack.get(st.stack.size() - 1).vtype().kind() == TypeKind.I32;
                    int vecParam = (srcStack != null && srcStack.length >= 2) ? srcStack[srcStack.length - 2] : -1;
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                            if (idxIsInt) {
                                cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                                cb.invokestatic(RT_INTERNAL, "vecGetI64LenInt", DESC_LEN_JI_J);
                            } else {
                                cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                                cb.invokestatic(RT_INTERNAL, "vecGetI64Len", DESC_LEN_JJ_J);
                            }
                        } else if (idxIsInt) {
                            cb.invokestatic(RT_INTERNAL, "vecGetI64SegInt", DESC_SEG_JI_J);
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecGetI64Seg", DESC_SEG_JJ_J);
                        }
                    } else {
                        if (idxIsInt) cb.u1(OP_I2L);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecGetI64", DESC_RT_JJ_J);
                    }
                }
                case VEC_SET_I64 -> {
                    int r = st.stack.get(st.stack.size() - 3).vtype().region();
                    if (!emitSelfRecFast && r >= 0 && r < fn.numRegions && st.openVecs[r] != null) {
                        cb.varOp(OP_ILOAD, regionBaseSlot + r);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                        if (regionCanGrowVec[r]) {
                            reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                        }
                    }
                    boolean idxIsInt = st.stack.get(st.stack.size() - 2).vtype().kind() == TypeKind.I32;
                    int vecParam = (srcStack != null && srcStack.length >= 3) ? srcStack[srcStack.length - 3] : -1;
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                            if (idxIsInt) {
                                cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                                cb.invokestatic(RT_INTERNAL, "vecSetI64LenInt", DESC_LEN_JIJ_V);
                            } else {
                                cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                                cb.invokestatic(RT_INTERNAL, "vecSetI64Len", DESC_LEN_JJJ_V);
                            }
                        } else if (idxIsInt) {
                            cb.invokestatic(RT_INTERNAL, "vecSetI64SegInt", DESC_SEG_JIJ_V);
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecSetI64Seg", DESC_SEG_JJJ_V);
                        }
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecSetI64", DESC_RT_JJJ_V);
                    }
                }
                case VEC_GET_F64 -> {
                    int r = st.stack.get(st.stack.size() - 2).vtype().region();
                    if (!emitSelfRecFast && r >= 0 && r < fn.numRegions && st.openVecs[r] != null) {
                        cb.varOp(OP_ILOAD, regionBaseSlot + r);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                        if (regionCanGrowVec[r]) {
                            reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                        }
                    }
                    boolean idxIsInt = st.stack.get(st.stack.size() - 1).vtype().kind() == TypeKind.I32;
                    int vecParam = (srcStack != null && srcStack.length >= 2) ? srcStack[srcStack.length - 2] : -1;
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                            if (idxIsInt) {
                                cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                                cb.invokestatic(RT_INTERNAL, "vecGetF64LenInt", DESC_LEN_JI_D);
                            } else {
                                cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                                cb.invokestatic(RT_INTERNAL, "vecGetF64Len", DESC_LEN_JJ_D);
                            }
                        } else if (idxIsInt) {
                            cb.invokestatic(RT_INTERNAL, "vecGetF64SegInt", DESC_SEG_JI_D);
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecGetF64Seg", DESC_SEG_JJ_D);
                        }
                    } else {
                        if (idxIsInt) cb.u1(OP_I2L);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecGetF64", DESC_RT_JJ_D);
                    }
                }
                case VEC_SET_F64 -> {
                    int r = st.stack.get(st.stack.size() - 3).vtype().region();
                    if (!emitSelfRecFast && r >= 0 && r < fn.numRegions && st.openVecs[r] != null) {
                        cb.varOp(OP_ILOAD, regionBaseSlot + r);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                        if (regionCanGrowVec[r]) {
                            reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                        }
                    }
                    boolean idxIsInt = st.stack.get(st.stack.size() - 2).vtype().kind() == TypeKind.I32;
                    int vecParam = (srcStack != null && srcStack.length >= 3) ? srcStack[srcStack.length - 3] : -1;
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                            if (idxIsInt) {
                                cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                                cb.invokestatic(RT_INTERNAL, "vecSetF64LenInt", DESC_LEN_JID_V);
                            } else {
                                cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                                cb.invokestatic(RT_INTERNAL, "vecSetF64Len", DESC_LEN_JJD_V);
                            }
                        } else if (idxIsInt) {
                            cb.invokestatic(RT_INTERNAL, "vecSetF64SegInt", DESC_SEG_JID_V);
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecSetF64Seg", DESC_SEG_JJD_V);
                        }
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecSetF64", DESC_RT_JJD_V);
                    }
                }
                case VEC_GET_ELEM_REF -> {
                    int sz = module.structs.get((int) ins.arg0).byteSize;
                    int r = st.stack.get(st.stack.size() - 2).vtype().region();
                    if (!emitSelfRecFast && r >= 0 && r < fn.numRegions && st.openVecs[r] != null) {
                        cb.varOp(OP_ILOAD, regionBaseSlot + r);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                        if (regionCanGrowVec[r]) {
                            reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                        }
                    }
                    boolean idxIsInt = st.stack.get(st.stack.size() - 1).vtype().kind() == TypeKind.I32;
                    int vecParam = (srcStack != null && srcStack.length >= 2) ? srcStack[srcStack.length - 2] : -1;
                    cb.pushInt(sz);
                    if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                        if (idxIsInt) {
                            cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                            cb.invokestatic(RT_INTERNAL, "vecGetElemRefLenInt", "(JIII)J");
                        } else {
                            cb.varOp(OP_ILOAD, vecLenSlot[vecParam]);
                            cb.invokestatic(RT_INTERNAL, "vecGetElemRefLen", "(JJII)J");
                        }
                    } else if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (idxIsInt) cb.invokestatic(RT_INTERNAL, "vecGetElemRefSegInt", DESC_SEG_JII_J);
                        else cb.invokestatic(RT_INTERNAL, "vecGetElemRefSeg", DESC_SEG_JJI_J);
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecGetElemRef", DESC_RT_JJI_J);
                    }
                }
                case PUSH_STR_LIT -> {
                    cb.getstatic(className, "_gvm$strings", "[J");
                    cb.pushInt((int) ins.arg0);
                    cb.u1(OP_LALOAD);
                }
                case STR_CONCAT -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "strConcat", DESC_RT_JJI_J);
                    reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, false);
                }
                case STR_LEN -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "strLen", DESC_RT_J_J); }
                case STR_EQ -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "strEq", DESC_RT_JJ_J); }
                case MAP_NEW -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.pushInt(ins.arg1);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "mapNew", DESC_RT_II_J);
                    reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, false);
                }
                case MAP_SET -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "mapSet", DESC_RT_JJJ_V); }
                case MAP_GET -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "mapGet", DESC_RT_JJ_J); }
                case MAP_LEN -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "mapLen", DESC_RT_J_J); }
                case MAP_DELETE -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "mapDelete", DESC_RT_JJ_V); }
                case UNION_PACK -> {
                    int r = (int) ins.arg0;
                    int uidx = ins.arg1 >> 8;
                    int tag = ins.arg1 & 0xFF;
                    UnionDef ud = module.unions.get(uidx);
                    int srcSz = module.structs.get(ud.implStructs.get(tag)).byteSize;
                    cb.varOp(OP_ILOAD, regionBaseSlot + r);
                    cb.pushInt(ud.byteSize);
                    cb.pushInt(tag);
                    cb.pushInt(srcSz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "unionPack", DESC_RT_JIIII_J);
                    reloadRegionState(cb, fn, r, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, false);
                }
                case UNION_TAG -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "unionTag", DESC_RT_J_J); }
                case UNION_UNPACK -> { cb.pushLong(8L); cb.u1(OP_LADD); }
                case INVOKE -> {
                    int calleeIdx = (int) ins.arg0;
                    if (!emitSelfRecFast) {
                        Set<Integer> flushed = null;
                        for (int j = 0; j < ins.regionMap.length; j++) {
                            int cr = ins.regionMap[j];
                            if (cr >= 0 && cr < fn.numRegions && st.openVecs[cr] != null) {
                                boolean calleeUses = !fnHasFastAbi[calleeIdx] || allFnAccessedRegionList.get(calleeIdx).contains(j);
                                if (calleeUses) {
                                    if (flushed == null) flushed = new HashSet<>();
                                    if (flushed.add(cr)) {
                                        cb.varOp(OP_ILOAD, regionBaseSlot + cr);
                                        cb.varOp(OP_ALOAD, rtSlot);
                                        cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                                        if (regionCanGrowVec[cr]) {
                                            reloadRegionState(cb, fn, cr, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                                        }
                                    }
                                }
                            }
                        }
                    }
                    boolean callFast = false;
                    int[] fastVecCallerSlots = null;
                    if (fnHasFastAbi[calleeIdx]) {
                        List<Integer> cAcc = allFnAccessedRegionList.get(calleeIdx);
                        List<Integer> cVecs = allFnHoistedVecParams.get(calleeIdx);
                        boolean ok = true;
                        for (int cr : cAcc) {
                            if (cr >= ins.regionMap.length) { ok = false; break; }
                            int mr = ins.regionMap[cr];
                            if (mr < 0 || mr >= segSlot.length || segSlot[mr] < 0) { ok = false; break; }
                        }
                        if (ok && !cVecs.isEmpty()) {
                            int nCParams = module.functions.get(calleeIdx).paramTypes.size();
                            if (srcStack == null || srcStack.length < nCParams) {
                                ok = false;
                            } else {
                                fastVecCallerSlots = new int[cVecs.size()];
                                int base = srcStack.length - nCParams;
                                for (int k = 0; k < cVecs.size(); k++) {
                                    int callerP = srcStack[base + cVecs.get(k)];
                                    if (callerP < 0 || vecLenSlot[callerP] < 0) {
                                        ok = false;
                                        break;
                                    }
                                    fastVecCallerSlots[k] = vecLenSlot[callerP];
                                }
                            }
                        }
                        callFast = ok;
                    }
                    if (callFast) {
                        for (int cr : allFnAccessedRegionList.get(calleeIdx)) {
                            cb.varOp(OP_ALOAD, segSlot[ins.regionMap[cr]]);
                        }
                        if (fastVecCallerSlots != null) {
                            for (int vslot : fastVecCallerSlots) {
                                cb.varOp(OP_ILOAD, vslot);
                            }
                        }
                        cb.invokestatic(className, fnFastName[calleeIdx], fnFastDesc[calleeIdx]);
                    } else {
                        FunctionDef callee = module.functions.get(calleeIdx);
                        for (int cr : ins.regionMap) cb.varOp(OP_ILOAD, regionBaseSlot + cr);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(className, "_gvm$" + callee.name, fnInternalDesc[calleeIdx]);
                        if (fnAllocates[calleeIdx]) {
                            Set<Integer> reloaded = new HashSet<>();
                            for (int cr : ins.regionMap) {
                                if (reloaded.add(cr)) {
                                    reloadRegionState(cb, fn, cr, regionBaseSlot, rtSlot, segSlot, vecLenSlot, localJvmSlot, true);
                                }
                            }
                        }
                    }
                }
                case RET -> {
                    if (!emitSelfRecFast) {
                        for (int r = 0; r < fn.numRegions; r++) {
                            if (st.openVecs[r] != null) {
                                cb.varOp(OP_ILOAD, regionBaseSlot + r);
                                cb.varOp(OP_ALOAD, rtSlot);
                                cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                            }
                        }
                    }
                    TypeKind rk = fn.returnTypes.get(0).kind();
                    cb.u1(rk == TypeKind.I32 ? OP_IRETURN : (rk == TypeKind.F64 ? OP_DRETURN : OP_LRETURN));
                }
                case RET_VOID -> {
                    if (!emitSelfRecFast) {
                        for (int r = 0; r < fn.numRegions; r++) {
                            if (st.openVecs[r] != null) {
                                cb.varOp(OP_ILOAD, regionBaseSlot + r);
                                cb.varOp(OP_ALOAD, rtSlot);
                                cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                            }
                        }
                    }
                    cb.u1(OP_RETURN);
                }
                case PRINT_I32 -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "printI32", DESC_RT_I_V); }
                case PRINT_I64 -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "printI64", DESC_RT_J_V); }
                case PRINT_F64 -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "printF64", DESC_RT_D_V); }
                case PRINT_BOOL -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "printBool", DESC_RT_J_V); }
                case PRINT_STR -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "printStr", DESC_RT_J_V); }
                case PRINT_VEC_I64 -> {
                    int r = st.stack.get(st.stack.size() - 1).vtype().region();
                    if (!emitSelfRecFast && r >= 0 && r < fn.numRegions && st.openVecs[r] != null) {
                        cb.varOp(OP_ILOAD, regionBaseSlot + r);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecFlushLen", DESC_RT_I_V);
                    }
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "printVecI64", DESC_RT_J_V);
                }
            }
            pc++;
        }

        for (int[] ps : patchSites4) {
            int site = ps[0];
            int targetPc = ps[1];
            cb.patchI4(site + 1, pcOffsets[targetPc] - site);
        }
        for (int[] ps : patchSites2) {
            int site = ps[0];
            int targetPc = ps[1];
            cb.patchI2(site + 1, pcOffsets[targetPc] - site);
        }

        if (emitSelfRecFast) {
            methods.add(new MethodRec(ACC_PRIVATE | ACC_STATIC, fastName, fastDesc, cb.toBytes(), maxJvmStack, totalLocals));
        } else {
            methods.add(new MethodRec(ACC_PUBLIC | ACC_STATIC, "_gvm$" + fn.name, fnInternalDesc[fnIdx], cb.toBytes(), maxJvmStack, totalLocals));
        }
    }

    // Reloads hoisted ByteBuffer (for growable arena regions) and hoisted int vecLen (when vectors on region r may grow).
    private void reloadRegionState(
            CodeBuf cb, FunctionDef fn, int r, int regionBaseSlot, int rtSlot,
            int[] segSlot, int[] vecLenSlot, int[] localJvmSlot, boolean reloadVecLens
    ) {
        if (r < 0 || r >= segSlot.length || segSlot[r] < 0) return;
        if (r == fn.arenaRegion) {
            cb.varOp(OP_ALOAD, rtSlot);
            cb.getfield(RT_INTERNAL, "stacks", SEG_ARR_DESC);
            cb.varOp(OP_ILOAD, regionBaseSlot + r);
            cb.u1(OP_AALOAD);
            cb.varOp(OP_ASTORE, segSlot[r]);
        }
        if (reloadVecLens) {
            for (int p = 0; p < vecLenSlot.length; p++) {
                if (vecLenSlot[p] >= 0 && fn.paramTypes.get(p).region() == r) {
                    cb.varOp(OP_ALOAD, segSlot[r]);
                    cb.varOp(OP_LLOAD, localJvmSlot[p]);
                    cb.u1(OP_L2I);
                    cb.invokevirtual("java/nio/ByteBuffer", "getLong", "(I)J");
                    cb.u1(OP_L2I);
                    cb.varOp(OP_ISTORE, vecLenSlot[p]);
                }
            }
        }
    }

    private void maybeEmitPublicBridge(FunctionDef fn, int fnIdx) {
        if (fn.name.equals("main")) {
            CodeBuf cb = new CodeBuf(cp);
            cb.invokestatic(RT_INTERNAL, "current", "()" + RT_DESC);
            cb.varOp(OP_ASTORE, 1);
            for (int r = 0; r < fn.numRegions; r++) cb.pushInt(r);
            cb.varOp(OP_ALOAD, 1);
            cb.invokestatic(className, "_gvm$main", fnInternalDesc[fnIdx]);
            cb.u1(OP_RETURN);
            methods.add(new MethodRec(ACC_PUBLIC | ACC_STATIC, "main", "([Ljava/lang/String;)V", cb.toBytes(), fn.numRegions + 4, 2));
            return;
        }

        String prefix = simpleName + "__";
        if (!fn.name.startsWith(prefix)) return;
        String javaName = fn.name.substring(prefix.length());
        if (javaName.startsWith("init_") || fn.returnTypes.size() > 1) return;

        // First-class GvmArena bridge + idiomatic arena-free auto-managed factory/instance API
        if (fn.arenaRegion >= 0) {
            emitArenaPublicBridge(fn, fnIdx, javaName);
            if (hasManagedObjectApi) {
                if (isArenaCreator(fn)) {
                    emitManagedFactory(fn, javaName);
                } else if (isArenaInstanceOp(fn)) {
                    emitManagedInstanceMethod(fn, javaName);
                }
            }
            return;
        }

        ValueType retVt = fn.returnTypes.isEmpty() ? ValueType.voidType() : fn.returnTypes.get(0);
        String retDesc = bridgeRetDesc(retVt);
        if (retDesc == null) return;

        List<String> paramDescs = new ArrayList<>();
        for (ValueType pt : fn.paramTypes) {
            String pd = bridgeParamDesc(pt);
            if (pd == null) return;
            paramDescs.add(pd);
        }

        String bridgeDesc = "(" + String.join("", paramDescs) + ")" + retDesc;
        CodeBuf cb = new CodeBuf(cp);

        int[] inSlots = new int[paramDescs.size()];
        int nextSlot = 0;
        for (int i = 0; i < paramDescs.size(); i++) {
            inSlots[i] = nextSlot;
            nextSlot += (paramDescs.get(i).equals("J") || paramDescs.get(i).equals("D")) ? 2 : 1;
        }
        int rtSlot = nextSlot++;
        cb.invokestatic(RT_INTERNAL, "current", "()" + RT_DESC);
        cb.varOp(OP_ASTORE, rtSlot);

        List<Integer> markedRegions = new ArrayList<>();
        Map<Integer, Integer> marshaledSlots = new HashMap<>();
        for (int i = 0; i < fn.paramTypes.size(); i++) {
            ValueType pt = fn.paramTypes.get(i);
            if (pt.isRef() && pt.region() >= 0) {
                cb.pushInt(pt.region());
                cb.varOp(OP_ALOAD, rtSlot);
                cb.invokestatic(RT_INTERNAL, "mark", "(I" + RT_DESC + ")V");
                markedRegions.add(pt.region());

                cb.varOp(OP_ALOAD, inSlots[i]);
                cb.pushInt(pt.region());
                cb.varOp(OP_ALOAD, rtSlot);
                if (pt.isRefStr()) cb.invokestatic(RT_INTERNAL, "copyStrToStack", "(Ljava/lang/String;I" + RT_DESC + ")J");
                else cb.invokestatic(RT_INTERNAL, "copyLongArrayToStack", "([JI" + RT_DESC + ")J");
                int mslot = nextSlot;
                nextSlot += 2;
                cb.varOp(OP_LSTORE, mslot);
                marshaledSlots.put(i, mslot);
            }
        }

        if (retVt.isRef() && retVt.region() >= 0) {
            cb.pushInt(retVt.region());
            cb.varOp(OP_ALOAD, rtSlot);
            cb.invokestatic(RT_INTERNAL, "mark", "(I" + RT_DESC + ")V");
            markedRegions.add(retVt.region());
        }

        for (int i = 0; i < fn.paramTypes.size(); i++) {
            String pd = paramDescs.get(i);
            if (marshaledSlots.containsKey(i)) cb.varOp(OP_LLOAD, marshaledSlots.get(i));
            else if (pd.equals("I")) cb.varOp(OP_ILOAD, inSlots[i]);
            else if (pd.equals("J")) cb.varOp(OP_LLOAD, inSlots[i]);
            else if (pd.equals("D")) cb.varOp(OP_DLOAD, inSlots[i]);
            else if (pd.equals("Z")) { cb.varOp(OP_ILOAD, inSlots[i]); cb.u1(OP_I2L); }
        }
        for (int r = 0; r < fn.numRegions; r++) cb.pushInt(r);
        cb.varOp(OP_ALOAD, rtSlot);
        cb.invokestatic(className, "_gvm$" + fn.name, fnInternalDesc[fnIdx]);

        int retLocal = -1;
        if (retVt.kind() != TypeKind.VOID) {
            if (retVt.isRef()) {
                cb.varOp(OP_ALOAD, rtSlot);
                if (retVt.isRefStr()) cb.invokestatic(RT_INTERNAL, "copyStrToJava", "(J" + RT_DESC + ")Ljava/lang/String;");
                else cb.invokestatic(RT_INTERNAL, "copyVecI64ToJava", "(J" + RT_DESC + ")[J");
                if (!markedRegions.isEmpty()) {
                    retLocal = nextSlot++;
                    cb.varOp(OP_ASTORE, retLocal);
                }
            } else if (!markedRegions.isEmpty()) {
                retLocal = nextSlot;
                nextSlot += (retVt.kind() == TypeKind.I32 ? 1 : 2);
                cb.varOp(retVt.kind() == TypeKind.I32 ? OP_ISTORE : (retVt.kind() == TypeKind.F64 ? OP_DSTORE : OP_LSTORE), retLocal);
            }
        }

        for (int i = markedRegions.size() - 1; i >= 0; i--) {
            cb.pushInt(markedRegions.get(i));
            cb.varOp(OP_ALOAD, rtSlot);
            cb.invokestatic(RT_INTERNAL, "reset", "(I" + RT_DESC + ")V");
        }

        if (retVt.kind() == TypeKind.VOID) {
            cb.u1(OP_RETURN);
        } else if (retVt.isRef()) {
            if (retLocal >= 0) cb.varOp(OP_ALOAD, retLocal);
            cb.u1(OP_ARETURN);
        } else if (retVt.kind() == TypeKind.I32) {
            if (retLocal >= 0) cb.varOp(OP_ILOAD, retLocal);
            cb.u1(OP_IRETURN);
        } else if (retVt.kind() == TypeKind.F64) {
            if (retLocal >= 0) cb.varOp(OP_DLOAD, retLocal);
            cb.u1(OP_DRETURN);
        } else if (retVt.kind() == TypeKind.BOOL) {
            if (retLocal >= 0) cb.varOp(OP_LLOAD, retLocal);
            cb.u1(OP_LCONST_0);
            cb.u1(OP_LCMP);
            cb.u1(OP_IFEQ);
            cb.i2(7);
            cb.u1(OP_ICONST_1);
            cb.u1(OP_GOTO);
            cb.i2(4);
            cb.u1(OP_ICONST_0);
            cb.u1(OP_IRETURN);
        } else {
            if (retLocal >= 0) cb.varOp(OP_LLOAD, retLocal);
            cb.u1(OP_LRETURN);
        }

        methods.add(new MethodRec(
                ACC_PUBLIC | ACC_STATIC,
                javaName,
                bridgeDesc,
                cb.toBytes(),
                Math.max(16, fn.paramTypes.size() * 2 + fn.numRegions + 6),
                nextSlot + 2
        ));
    }

    private void emitArenaPublicBridge(FunctionDef fn, int fnIdx, String javaName) {
        ValueType retVt = fn.returnTypes.isEmpty() ? ValueType.voidType() : fn.returnTypes.get(0);
        String retDesc = switch (retVt.kind()) {
            case VOID -> "V";
            case I32 -> "I";
            case F64 -> "D";
            case BOOL -> "Z";
            default -> "J"; // I64 or off-heap arena handle (ref)
        };

        List<String> paramDescs = new ArrayList<>();
        paramDescs.add(ARENA_DESC);
        for (ValueType pt : fn.paramTypes) {
            String pd = switch (pt.kind()) {
                case I32 -> "I";
                case F64 -> "D";
                case BOOL -> "Z";
                default -> "J"; // I64 or validated arena handle (ref)
            };
            paramDescs.add(pd);
        }
        String bridgeDesc = "(" + String.join("", paramDescs) + ")" + retDesc;
        CodeBuf cb = new CodeBuf(cp);

        int[] inSlots = new int[paramDescs.size()];
        int nextSlot = 0;
        for (int i = 0; i < paramDescs.size(); i++) {
            inSlots[i] = nextSlot;
            nextSlot += (paramDescs.get(i).equals("J") || paramDescs.get(i).equals("D")) ? 2 : 1;
        }
        int rtSlot = nextSlot++;
        int arenaSidSlot = nextSlot++;
        int retSlot = -1;
        if (retVt.kind() != TypeKind.VOID) {
            retSlot = nextSlot;
            nextSlot += 2;
        }
        int excSlot = nextSlot++;

        // Enter arena (confined/pooled: zero ThreadLocal lookup; auto: ephemeral mount on S252)
        cb.varOp(OP_ALOAD, 0);
        cb.invokevirtual(ARENA_INTERNAL, "enterRuntime", "()" + RT_DESC);
        cb.varOp(OP_ASTORE, rtSlot);
        cb.varOp(OP_ALOAD, 0);
        cb.invokevirtual(ARENA_INTERNAL, "enterStackId", "()I");
        cb.varOp(OP_ISTORE, arenaSidSlot);

        int tryStart = cb.pos();
        // Push validated GVM arguments
        for (int i = 0; i < fn.paramTypes.size(); i++) {
            ValueType pt = fn.paramTypes.get(i);
            int slot = inSlots[i + 1];
            if (pt.isRef()) {
                cb.varOp(OP_ALOAD, 0);
                cb.varOp(OP_LLOAD, slot);
                cb.invokevirtual(ARENA_INTERNAL, "validateRef", "(J)J");
            } else if (pt.kind() == TypeKind.I32) {
                cb.varOp(OP_ILOAD, slot);
            } else if (pt.kind() == TypeKind.F64) {
                cb.varOp(OP_DLOAD, slot);
            } else if (pt.kind() == TypeKind.BOOL) {
                cb.varOp(OP_ILOAD, slot);
                cb.u1(OP_I2L);
            } else {
                cb.varOp(OP_LLOAD, slot);
            }
        }

        // Region map: r0 = arena stackId (S32..S251 or S252), r1.. = scratch stacks S0, S1, ...
        for (int r = 0; r < fn.numRegions; r++) {
            if (r == fn.arenaRegion) cb.varOp(OP_ILOAD, arenaSidSlot);
            else cb.pushInt(r - 1);
        }
        cb.varOp(OP_ALOAD, rtSlot);
        cb.invokestatic(className, "_gvm$" + fn.name, fnInternalDesc[fnIdx]);

        if (retVt.kind() == TypeKind.I32) {
            cb.varOp(OP_ISTORE, retSlot);
        } else if (retVt.kind() == TypeKind.F64) {
            cb.varOp(OP_DSTORE, retSlot);
        } else if (retVt.kind() != TypeKind.VOID) {
            cb.varOp(OP_LSTORE, retSlot);
        }
        int tryEnd = cb.pos();

        // Normal exit: leave arena
        cb.varOp(OP_ALOAD, 0);
        cb.varOp(OP_ALOAD, rtSlot);
        cb.invokevirtual(ARENA_INTERNAL, "leave", "(" + RT_DESC + ")V");

        if (retVt.kind() == TypeKind.VOID) {
            cb.u1(OP_RETURN);
        } else if (retVt.kind() == TypeKind.I32) {
            cb.varOp(OP_ILOAD, retSlot);
            cb.u1(OP_IRETURN);
        } else if (retVt.kind() == TypeKind.F64) {
            cb.varOp(OP_DLOAD, retSlot);
            cb.u1(OP_DRETURN);
        } else if (retVt.kind() == TypeKind.BOOL) {
            cb.varOp(OP_LLOAD, retSlot);
            cb.u1(OP_LCONST_0);
            cb.u1(OP_LCMP);
            cb.u1(OP_IFEQ);
            cb.i2(7);
            cb.u1(OP_ICONST_1);
            cb.u1(OP_GOTO);
            cb.i2(4);
            cb.u1(OP_ICONST_0);
            cb.u1(OP_IRETURN);
        } else {
            cb.varOp(OP_LLOAD, retSlot);
            cb.u1(OP_LRETURN);
        }

        // Exception exit: leave arena before rethrowing
        int handlerPc = cb.pos();
        cb.varOp(OP_ASTORE, excSlot);
        cb.varOp(OP_ALOAD, 0);
        cb.varOp(OP_ALOAD, rtSlot);
        cb.invokevirtual(ARENA_INTERNAL, "leave", "(" + RT_DESC + ")V");
        cb.varOp(OP_ALOAD, excSlot);
        cb.u1(OP_ATHROW);

        methods.add(new MethodRec(
                ACC_PUBLIC | ACC_STATIC,
                javaName,
                bridgeDesc,
                cb.toBytes(),
                Math.max(16, fn.paramTypes.size() * 2 + fn.numRegions + 6),
                nextSlot + 2,
                List.of(new ExcEntry(tryStart, tryEnd, handlerPc, 0))
        ));

        // Optimization #4: Zero-branch fast bridge `<javaName>$pooled` for GvmScopeOptimizer-owned local pooled arenas
        // (skips isAutoManaged check, validateRef, and try/finally leave — 100% C2-inlined!).
        // For pure arena methods accessing only the arena region, call `_gvm$fn$fast` directly with `arena.pooledSegment()`!
        boolean directPureFast = fnHasFastAbi[fnIdx]
                && (allFnAccessedRegionList.get(fnIdx).isEmpty()
                || (allFnAccessedRegionList.get(fnIdx).size() == 1
                && allFnAccessedRegionList.get(fnIdx).get(0) == fn.arenaRegion));
        CodeBuf fb = new CodeBuf(cp);
        int fTmpSlot = nextSlot; // reuse free local slot
        if (directPureFast) {
            boolean needsSeg = !allFnAccessedRegionList.get(fnIdx).isEmpty();
            if (needsSeg) {
                fb.varOp(OP_ALOAD, 0);
                fb.invokevirtual(ARENA_INTERNAL, "pooledSegment", "()" + SEG_DESC);
                fb.varOp(OP_ASTORE, fTmpSlot);
            }
            for (int i = 0; i < fn.paramTypes.size(); i++) {
                ValueType pt = fn.paramTypes.get(i);
                int slot = inSlots[i + 1];
                if (pt.kind() == TypeKind.I32) fb.varOp(OP_ILOAD, slot);
                else if (pt.kind() == TypeKind.F64) fb.varOp(OP_DLOAD, slot);
                else if (pt.kind() == TypeKind.BOOL) { fb.varOp(OP_ILOAD, slot); fb.u1(OP_I2L); }
                else fb.varOp(OP_LLOAD, slot);
            }
            if (needsSeg) {
                fb.varOp(OP_ALOAD, fTmpSlot);
            }
            for (int vp : allFnHoistedVecParams.get(fnIdx)) {
                fb.varOp(OP_ALOAD, fTmpSlot);
                fb.varOp(OP_LLOAD, inSlots[vp + 1]);
                fb.u1(OP_L2I);
                fb.invokevirtual("java/nio/ByteBuffer", "getLong", "(I)J");
                fb.u1(OP_L2I);
            }
            fb.invokestatic(className, fnFastName[fnIdx], fnFastDesc[fnIdx]);
        } else {
            fb.varOp(OP_ALOAD, 0);
            fb.invokevirtual(ARENA_INTERNAL, "pooledRuntime", "()" + RT_DESC);
            fb.varOp(OP_ASTORE, fTmpSlot);
            for (int i = 0; i < fn.paramTypes.size(); i++) {
                ValueType pt = fn.paramTypes.get(i);
                int slot = inSlots[i + 1];
                if (pt.kind() == TypeKind.I32) fb.varOp(OP_ILOAD, slot);
                else if (pt.kind() == TypeKind.F64) fb.varOp(OP_DLOAD, slot);
                else if (pt.kind() == TypeKind.BOOL) { fb.varOp(OP_ILOAD, slot); fb.u1(OP_I2L); }
                else fb.varOp(OP_LLOAD, slot);
            }
            for (int r = 0; r < fn.numRegions; r++) {
                if (r == fn.arenaRegion) {
                    fb.varOp(OP_ALOAD, 0);
                    fb.invokevirtual(ARENA_INTERNAL, "pooledStackId", "()I");
                } else {
                    fb.pushInt(r - 1);
                }
            }
            fb.varOp(OP_ALOAD, fTmpSlot);
            fb.invokestatic(className, "_gvm$" + fn.name, fnInternalDesc[fnIdx]);
        }
        if (retVt.kind() == TypeKind.VOID) {
            fb.u1(OP_RETURN);
        } else if (retVt.kind() == TypeKind.I32) {
            fb.u1(OP_IRETURN);
        } else if (retVt.kind() == TypeKind.F64) {
            fb.u1(OP_DRETURN);
        } else if (retVt.kind() == TypeKind.BOOL) {
            fb.u1(OP_LCONST_0);
            fb.u1(OP_LCMP);
            fb.u1(OP_IFEQ);
            fb.i2(7);
            fb.u1(OP_ICONST_1);
            fb.u1(OP_GOTO);
            fb.i2(4);
            fb.u1(OP_ICONST_0);
            fb.u1(OP_IRETURN);
        } else {
            fb.u1(OP_LRETURN);
        }
        methods.add(new MethodRec(
                ACC_PUBLIC | ACC_STATIC,
                javaName + "$pooled",
                bridgeDesc,
                fb.toBytes(),
                Math.max(16, fn.paramTypes.size() * 2 + fn.numRegions + 6),
                fTmpSlot + 2
        ));
    }

    /**
     * Emits arena-free static factory: `public static <ClassName> create(p0, ...)`
     * Default runtime behavior uses `GvmArena.openAuto()` (GC-managed off-heap slab).
     * When non-escaping in a Java caller, `GvmScopeOptimizer` rewrites this to a pooled arena + scalar handle (0 B heap).
     */
    private void emitManagedFactory(FunctionDef fn, String javaName) {
        List<String> userParams = new ArrayList<>();
        for (ValueType pt : fn.paramTypes) {
            userParams.add(switch (pt.kind()) {
                case I32 -> "I";
                case F64 -> "D";
                case BOOL -> "Z";
                default -> "J";
            });
        }
        String factoryDesc = "(" + String.join("", userParams) + ")L" + className + ";";
        String staticArenaDesc = "(" + ARENA_DESC + String.join("", userParams) + ")J";

        CodeBuf cb = new CodeBuf(cp);
        int[] inSlots = new int[userParams.size()];
        int nextSlot = 0;
        for (int i = 0; i < userParams.size(); i++) {
            inSlots[i] = nextSlot;
            nextSlot += (userParams.get(i).equals("J") || userParams.get(i).equals("D")) ? 2 : 1;
        }
        int arenaSlot = nextSlot++;
        int handleSlot = nextSlot;
        nextSlot += 2;

        cb.invokestatic(ARENA_INTERNAL, "openAuto", "()" + ARENA_DESC);
        cb.varOp(OP_ASTORE, arenaSlot);

        cb.varOp(OP_ALOAD, arenaSlot);
        for (int i = 0; i < userParams.size(); i++) {
            String pd = userParams.get(i);
            if (pd.equals("D")) cb.varOp(OP_DLOAD, inSlots[i]);
            else if (pd.equals("Z") || pd.equals("I")) cb.varOp(OP_ILOAD, inSlots[i]);
            else cb.varOp(OP_LLOAD, inSlots[i]);
        }
        cb.invokestatic(className, javaName, staticArenaDesc);
        cb.varOp(OP_LSTORE, handleSlot);

        cb.newObj(className);
        cb.u1(OP_DUP);
        cb.varOp(OP_ALOAD, arenaSlot);
        cb.varOp(OP_LLOAD, handleSlot);
        cb.invokespecial(className, "<init>", "(" + ARENA_DESC + "J)V");
        cb.u1(OP_ARETURN);

        methods.add(new MethodRec(
                ACC_PUBLIC | ACC_STATIC,
                javaName,
                factoryDesc,
                cb.toBytes(),
                Math.max(8, userParams.size() * 2 + 6),
                nextSlot + 2
        ));
    }

    /**
     * Emits arena-free instance method: `public <ret> op(p1, ...)` delegating to `op(this._gvm$arena, this._gvm$handle, p1, ...)`.
     */
    private void emitManagedInstanceMethod(FunctionDef fn, String javaName) {
        ValueType retVt = fn.returnTypes.isEmpty() ? ValueType.voidType() : fn.returnTypes.get(0);
        String retDesc = switch (retVt.kind()) {
            case VOID -> "V";
            case I32 -> "I";
            case F64 -> "D";
            case BOOL -> "Z";
            default -> "J";
        };
        List<String> extraParams = new ArrayList<>();
        for (int i = 1; i < fn.paramTypes.size(); i++) {
            extraParams.add(switch (fn.paramTypes.get(i).kind()) {
                case I32 -> "I";
                case F64 -> "D";
                case BOOL -> "Z";
                default -> "J";
            });
        }
        String instDesc = "(" + String.join("", extraParams) + ")" + retDesc;
        String staticArenaDesc = "(" + ARENA_DESC + "J" + String.join("", extraParams) + ")" + retDesc;

        CodeBuf cb = new CodeBuf(cp);
        int[] inSlots = new int[extraParams.size()];
        int nextSlot = 1; // slot 0 = this
        for (int i = 0; i < extraParams.size(); i++) {
            inSlots[i] = nextSlot;
            nextSlot += (extraParams.get(i).equals("J") || extraParams.get(i).equals("D")) ? 2 : 1;
        }

        cb.varOp(OP_ALOAD, 0);
        cb.getfield(className, "_gvm$arena", ARENA_DESC);
        cb.varOp(OP_ALOAD, 0);
        cb.getfield(className, "_gvm$handle", "J");
        for (int i = 0; i < extraParams.size(); i++) {
            String pd = extraParams.get(i);
            if (pd.equals("D")) cb.varOp(OP_DLOAD, inSlots[i]);
            else if (pd.equals("Z") || pd.equals("I")) cb.varOp(OP_ILOAD, inSlots[i]);
            else cb.varOp(OP_LLOAD, inSlots[i]);
        }
        cb.invokestatic(className, javaName, staticArenaDesc);

        if (retDesc.equals("V")) cb.u1(OP_RETURN);
        else if (retDesc.equals("D")) cb.u1(OP_DRETURN);
        else if (retDesc.equals("Z") || retDesc.equals("I")) cb.u1(OP_IRETURN);
        else cb.u1(OP_LRETURN);

        methods.add(new MethodRec(
                ACC_PUBLIC,
                javaName,
                instDesc,
                cb.toBytes(),
                Math.max(8, extraParams.size() * 2 + 6),
                nextSlot + 2
        ));
    }

    /**
     * General-purpose GVM-IR counted-loop specialization pass (Loop Versioning / Induction Variable Narrowing).
     *
     * Runs in 3 stages (immediately re-verified by `Verifier.verifyModule`):
     * 1. Outer-to-inner static constant-bounded loops: zero guard, zero slow-loop copy (rewritten in-place to `I32`).
     * 2. Innermost counted loops (including loop-carried small-step `I64` index/counter locals): single-branch bitmask
     *    range guard `((v1 | v2 | ...) >>> shift) == 0` + fast `I32` loop + exact 64-bit fallback loop.
     * 3. Bounded-size outer counted loops wrapping already-narrowed inner `I32` loops (e.g. CSR `for (r = 0; r < n; r++)`).
     */
    private static final class LoopOptimizer {
        private static final int SHIFT_ADD = 28; // max = 2^28 - 1 = 268,435,455
        private static final int SHIFT_MUL = 15; // max = 2^15 - 1 = 32,767
        private static final int MAX_VERSIONED_BODY_INS = 100;

        private record CountedLoop(
                int pcH, int pcStep, int pcJump, int iv,
                int limLoc, long limConst, boolean isLe,
                int stepKind, long stepConst, int stepLoc,
                Set<Integer> invNarrow, Set<Integer> derivedNarrow, Set<Integer> loopCarriedNarrow,
                List<Instruction> fastBody, List<Integer> fastBodyTargetMap,
                int guardShift, boolean staticInPlace, boolean ivLiveOut
        ) {}

        static void optimizeModule(Module module, List<FrameState[]> allStates) {
            boolean[][] mutRegionsCache = new boolean[module.functions.size()][];
            for (int i = 0; i < module.functions.size(); i++) {
                FunctionDef fn = module.functions.get(i);
                FrameState[] updated = optimizeFunction(module, fn, allStates.get(i), mutRegionsCache);
                allStates.set(i, updated);
            }
        }

        private static FrameState[] optimizeFunction(
                Module module, FunctionDef fn, FrameState[] states, boolean[][] mutRegionsCache
        ) {
            if (fn.code.size() < 10) return states;
            Map<Integer, Long> knownBoundedI32 = new HashMap<>();
            Set<Integer> slowFallbackHeaders = new HashSet<>();

            // Stage 1: Outer-to-inner static constant-bounded loops (zero guard, zero slow copy, in-place)
            for (int round = 0; round < 3; round++) {
                if (!runPass(fn, states, true, true, knownBoundedI32, slowFallbackHeaders)) break;
                states = Verifier.analyzeFunctionArray(module, fn, mutRegionsCache);
            }

            // Stage 2: Innermost guarded counted loops (with single-branch bitmask guard & loop-carried index narrowing)
            if (runPass(fn, states, false, false, knownBoundedI32, slowFallbackHeaders)) {
                states = Verifier.analyzeFunctionArray(module, fn, mutRegionsCache);
            }

            // Stage 3: Outer guarded counted loops wrapping already-narrowed inner loops (bounded size to avoid bloat)
            if (runPass(fn, states, false, true, knownBoundedI32, slowFallbackHeaders)) {
                states = Verifier.analyzeFunctionArray(module, fn, mutRegionsCache);
            }
            return states;
        }

        private static boolean runPass(
                FunctionDef fn, FrameState[] states, boolean staticOnly, boolean allowInnerLoops,
                Map<Integer, Long> knownBoundedI32, Set<Integer> slowFallbackHeaders
        ) {
            List<CountedLoop> loops = findCountedLoops(fn, states, staticOnly, allowInnerLoops, knownBoundedI32, slowFallbackHeaders);
            if (loops.isEmpty()) return false;

            loops.sort(Comparator.comparingInt(CountedLoop::pcH));
            Map<Integer, CountedLoop> loopByHeader = new HashMap<>();
            for (CountedLoop lp : loops) loopByHeader.put(lp.pcH, lp);

            int origLen = fn.code.size();
            int[] origToNewStart = new int[origLen + 1];
            Arrays.fill(origToNewStart, -1);

            List<Instruction> out = new ArrayList<>(origLen + loops.size() * 48);
            List<int[]> origJumpPatches = new ArrayList<>();
            Set<Integer> newSlowHeaders = new HashSet<>();

            int pc = 0;
            while (pc < origLen) {
                CountedLoop lp = loopByHeader.get(pc);
                if (lp == null) {
                    origToNewStart[pc] = out.size();
                    Instruction ins = copyIns(fn.code.get(pc));
                    if (ins.op == Op.JMP || ins.op == Op.JMP_IF_FALSE) {
                        origJumpPatches.add(new int[]{out.size(), (int) ins.arg0});
                    }
                    out.add(ins);
                    pc++;
                    continue;
                }

                origToNewStart[lp.pcH] = out.size();

                Map<Integer, Integer> shadow = new HashMap<>();
                int iv32 = allocI32Local(fn);
                shadow.put(lp.iv, iv32);
                if (lp.staticInPlace) {
                    knownBoundedI32.put(iv32, lp.limConst);
                }
                int lim32 = -1;
                if (lp.limLoc >= 0) lim32 = shadow.computeIfAbsent(lp.limLoc, k -> allocI32Local(fn));
                int step32 = -1;
                if (lp.stepKind == 1 || lp.stepKind == 2) step32 = allocI32Local(fn);
                List<Integer> invSorted = new ArrayList<>(lp.invNarrow);
                Collections.sort(invSorted);
                for (int v : invSorted) shadow.computeIfAbsent(v, k -> allocI32Local(fn));
                List<Integer> derSorted = new ArrayList<>(lp.derivedNarrow);
                Collections.sort(derSorted);
                for (int d : derSorted) shadow.computeIfAbsent(d, k -> allocI32Local(fn));
                List<Integer> lcSorted = new ArrayList<>(lp.loopCarriedNarrow);
                Collections.sort(lcSorted);
                for (int lc : lcSorted) shadow.computeIfAbsent(lc, k -> allocI32Local(fn));

                List<Integer> guardFailJumps = new ArrayList<>();
                if (!lp.staticInPlace) {
                    // Single-branch combined bitmask range guard: ((v1 | v2 | ... | vk) >>> shift) == 0L
                    LinkedHashSet<Integer> toGuard = new LinkedHashSet<>();
                    toGuard.add(lp.iv);
                    if (lp.limLoc >= 0) toGuard.add(lp.limLoc);
                    toGuard.addAll(invSorted);
                    toGuard.addAll(lcSorted);

                    boolean pushed = false;
                    for (int v : toGuard) {
                        out.add(new Instruction(Op.LOAD_LOCAL, v, 0, null));
                        if (pushed) out.add(new Instruction(Op.BOR, 0, 0, null));
                        pushed = true;
                    }
                    if (lp.stepKind == 1) {
                        out.add(new Instruction(Op.LOAD_LOCAL, lp.stepLoc, 0, null));
                        out.add(new Instruction(Op.PUSH_I64, 1L, 0, null));
                        out.add(new Instruction(Op.SUB, 0, 0, null));
                        if (pushed) out.add(new Instruction(Op.BOR, 0, 0, null));
                        pushed = true;
                    }
                    if (pushed) {
                        out.add(new Instruction(Op.PUSH_I64, lp.guardShift, 0, null));
                        out.add(new Instruction(Op.USHR, 0, 0, null));
                        out.add(new Instruction(Op.PUSH_I64, 0L, 0, null));
                        out.add(new Instruction(Op.EQ, 0, 0, null));
                        guardFailJumps.add(out.size());
                        out.add(new Instruction(Op.JMP_IF_FALSE, 0, 0, null));
                    }
                    if (lp.stepKind == 2) {
                        int stepShift = Math.max(1, lp.guardShift - 3); // stepConst <= 8 -> step <= 2^guardShift
                        out.add(new Instruction(Op.LOAD_LOCAL, lp.stepLoc, 0, null));
                        out.add(new Instruction(Op.PUSH_I64, 1L, 0, null));
                        out.add(new Instruction(Op.SUB, 0, 0, null));
                        out.add(new Instruction(Op.PUSH_I64, stepShift, 0, null));
                        out.add(new Instruction(Op.USHR, 0, 0, null));
                        out.add(new Instruction(Op.PUSH_I64, 0L, 0, null));
                        out.add(new Instruction(Op.EQ, 0, 0, null));
                        guardFailJumps.add(out.size());
                        out.add(new Instruction(Op.JMP_IF_FALSE, 0, 0, null));
                    }
                }

                emitI64ToI32Copy(out, lp.iv, iv32);
                if (lp.limLoc >= 0 && lp.limLoc != lp.iv) emitI64ToI32Copy(out, lp.limLoc, lim32);
                if (lp.stepKind == 1) {
                    emitI64ToI32Copy(out, lp.stepLoc, step32);
                } else if (lp.stepKind == 2) {
                    out.add(new Instruction(Op.LOAD_LOCAL, lp.stepLoc, 0, null));
                    out.add(new Instruction(Op.I64_TO_I32, 0, 0, null));
                    out.add(new Instruction(Op.PUSH_I32, (int) lp.stepConst, 0, null));
                    out.add(new Instruction(Op.I32_MUL, 0, 0, null));
                    out.add(new Instruction(Op.STORE_LOCAL, step32, 0, null));
                }
                for (int v : invSorted) {
                    if (v != lp.iv && v != lp.limLoc) emitI64ToI32Copy(out, v, shadow.get(v));
                }
                for (int lc : lcSorted) {
                    emitI64ToI32Copy(out, lc, shadow.get(lc));
                }

                int fastHeaderPc = out.size();
                out.add(new Instruction(Op.LOAD_LOCAL, iv32, 0, null));
                if (lp.limLoc >= 0) out.add(new Instruction(Op.LOAD_LOCAL, lim32, 0, null));
                else out.add(new Instruction(Op.PUSH_I32, (int) lp.limConst, 0, null));
                out.add(new Instruction(lp.isLe ? Op.I32_LE : Op.I32_LT, 0, 0, null));
                int fastExitJumpSite = out.size();
                out.add(new Instruction(Op.JMP_IF_FALSE, 0, 0, null));

                int bodyOrigStart = lp.pcH + 4;
                int bodyOrigEnd = lp.pcStep;
                int[] bodyOrigToFast = new int[bodyOrigEnd - bodyOrigStart + 2];
                Arrays.fill(bodyOrigToFast, -1);

                List<int[]> fastInternalJumps = new ArrayList<>();
                for (int i = 0; i < lp.fastBody.size(); i++) {
                    int origPc = lp.fastBodyTargetMap.get(i);
                    if (origPc >= bodyOrigStart && origPc < bodyOrigEnd && bodyOrigToFast[origPc - bodyOrigStart] < 0) {
                        bodyOrigToFast[origPc - bodyOrigStart] = out.size();
                    }
                    Instruction ins = copyIns(lp.fastBody.get(i));
                    if ((ins.op == Op.LOAD_LOCAL || ins.op == Op.STORE_LOCAL) && ins.arg0 < 0) {
                        ins.arg0 = shadow.get((int) (-ins.arg0 - 1));
                    }
                    if (ins.op == Op.JMP || ins.op == Op.JMP_IF_FALSE) {
                        fastInternalJumps.add(new int[]{out.size(), (int) ins.arg0});
                    }
                    out.add(ins);
                }

                int fastStepPc = out.size();
                out.add(new Instruction(Op.LOAD_LOCAL, iv32, 0, null));
                if (lp.stepKind == 0) out.add(new Instruction(Op.PUSH_I32, (int) lp.stepConst, 0, null));
                else out.add(new Instruction(Op.LOAD_LOCAL, step32, 0, null));
                out.add(new Instruction(Op.I32_ADD, 0, 0, null));
                out.add(new Instruction(Op.STORE_LOCAL, iv32, 0, null));
                out.add(new Instruction(Op.JMP, fastHeaderPc, 0, null));

                int fastExitPc = out.size();
                out.get(fastExitJumpSite).arg0 = fastExitPc;
                if (lp.ivLiveOut || !lp.staticInPlace) {
                    out.add(new Instruction(Op.LOAD_LOCAL, iv32, 0, null));
                    out.add(new Instruction(Op.I32_TO_I64, 0, 0, null));
                    out.add(new Instruction(Op.STORE_LOCAL, lp.iv, 0, null));
                }
                for (int lc : lcSorted) {
                    out.add(new Instruction(Op.LOAD_LOCAL, shadow.get(lc), 0, null));
                    out.add(new Instruction(Op.I32_TO_I64, 0, 0, null));
                    out.add(new Instruction(Op.STORE_LOCAL, lc, 0, null));
                }

                int origExit = lp.pcJump + 1;
                for (int[] jp : fastInternalJumps) {
                    int origT = jp[1];
                    if (origT == lp.pcStep) out.get(jp[0]).arg0 = fastStepPc;
                    else if (origT == origExit) out.get(jp[0]).arg0 = fastExitPc;
                    else out.get(jp[0]).arg0 = bodyOrigToFast[origT - bodyOrigStart];
                }

                if (!lp.staticInPlace) {
                    int skipSlowJumpSite = out.size();
                    out.add(new Instruction(Op.JMP, 0, 0, null));

                    int slowLoopStart = out.size();
                    newSlowHeaders.add(slowLoopStart);
                    for (int site : guardFailJumps) out.get(site).arg0 = slowLoopStart;
                    int[] slowOrigToNew = new int[lp.pcJump - lp.pcH + 1];
                    List<int[]> slowInternalJumps = new ArrayList<>();
                    for (int k = lp.pcH; k <= lp.pcJump; k++) {
                        slowOrigToNew[k - lp.pcH] = out.size();
                        if (slowFallbackHeaders.contains(k)) newSlowHeaders.add(out.size());
                        Instruction ins = copyIns(fn.code.get(k));
                        if (ins.op == Op.JMP || ins.op == Op.JMP_IF_FALSE) {
                            int origT = (int) ins.arg0;
                            if (origT >= lp.pcH && origT <= lp.pcJump) slowInternalJumps.add(new int[]{out.size(), origT});
                            else origJumpPatches.add(new int[]{out.size(), origT});
                        }
                        out.add(ins);
                    }
                    for (int[] jp : slowInternalJumps) out.get(jp[0]).arg0 = slowOrigToNew[jp[1] - lp.pcH];
                    origJumpPatches.add(new int[]{skipSlowJumpSite, origExit});
                }
                pc = origExit;
            }
            origToNewStart[origLen] = out.size();
            for (int[] jp : origJumpPatches) out.get(jp[0]).arg0 = origToNewStart[jp[1]];
            for (int oldSlowH : slowFallbackHeaders) {
                if (oldSlowH >= 0 && oldSlowH < origLen && origToNewStart[oldSlowH] >= 0) {
                    newSlowHeaders.add(origToNewStart[oldSlowH]);
                }
            }
            slowFallbackHeaders.clear();
            slowFallbackHeaders.addAll(newSlowHeaders);
            fn.code.clear();
            fn.code.addAll(out);
            return true;
        }

        private static int allocI32Local(FunctionDef fn) {
            int idx = fn.localTypes.size();
            fn.localTypes.add(ValueType.i32());
            return idx;
        }

        private static void emitI64ToI32Copy(List<Instruction> out, int srcI64, int dstI32) {
            out.add(new Instruction(Op.LOAD_LOCAL, srcI64, 0, null));
            out.add(new Instruction(Op.I64_TO_I32, 0, 0, null));
            out.add(new Instruction(Op.STORE_LOCAL, dstI32, 0, null));
        }

        private static Instruction copyIns(Instruction src) {
            return new Instruction(src.op, src.arg0, src.arg1, src.regionMap.length == 0 ? null : src.regionMap.clone());
        }

        private static List<CountedLoop> findCountedLoops(
                FunctionDef fn, FrameState[] states,
                boolean staticOnly, boolean allowInnerLoops,
                Map<Integer, Long> knownBoundedI32, Set<Integer> slowFallbackHeaders
        ) {
            int n = fn.code.size();
            List<int[]> candidates = new ArrayList<>();
            boolean[] isJumpTarget = new boolean[n];
            List<int[]> allJumps = new ArrayList<>();
            int[] totalLocalLoads = new int[fn.localTypes.size()];

            for (int i = 0; i < n; i++) {
                Instruction ins = fn.code.get(i);
                if (ins.op == Op.JMP) {
                    int t = (int) ins.arg0;
                    if (t >= 0 && t < n) isJumpTarget[t] = true;
                    allJumps.add(new int[]{i, t});
                    if (t >= 0 && t < i - 7 && !slowFallbackHeaders.contains(t)) {
                        candidates.add(new int[]{t, i});
                    }
                } else if (ins.op == Op.JMP_IF_FALSE) {
                    int t = (int) ins.arg0;
                    if (t >= 0 && t < n) isJumpTarget[t] = true;
                    allJumps.add(new int[]{i, t});
                } else if (ins.op == Op.LOAD_LOCAL) {
                    int l = (int) ins.arg0;
                    if (l >= 0 && l < totalLocalLoads.length) totalLocalLoads[l]++;
                }
            }
            if (candidates.isEmpty()) return List.of();

            // Outer-to-inner for static in-place passes; inner-to-outer for guarded passes
            if (staticOnly) {
                candidates.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(b[1], a[1]));
            } else {
                candidates.sort(Comparator.comparingInt(a -> a[1] - a[0]));
            }

            List<CountedLoop> found = new ArrayList<>();
            boolean[] covered = new boolean[n];
            for (int[] c : candidates) {
                int pcH = c[0], pcJump = c[1];
                boolean overlap = false;
                for (int k = pcH; k <= pcJump; k++) if (covered[k]) { overlap = true; break; }
                if (overlap) continue;
                CountedLoop lp = tryMatchCountedLoop(
                        fn, states, pcH, pcJump, staticOnly, allowInnerLoops,
                        knownBoundedI32, isJumpTarget, allJumps, totalLocalLoads
                );
                if (lp != null) {
                    found.add(lp);
                    for (int k = pcH; k <= pcJump; k++) covered[k] = true;
                }
            }
            return found;
        }

        private static CountedLoop tryMatchCountedLoop(
                FunctionDef fn, FrameState[] states, int pcH, int pcJump,
                boolean staticOnly, boolean allowInnerLoops, Map<Integer, Long> knownBoundedI32,
                boolean[] isJumpTarget, List<int[]> allJumps, int[] totalLocalLoads
        ) {
            int pcExit = pcJump + 1;
            long maxAddBound = (1L << SHIFT_ADD) - 1L;
            Instruction h0 = fn.code.get(pcH), h1 = fn.code.get(pcH + 1), h2 = fn.code.get(pcH + 2), h3 = fn.code.get(pcH + 3);
            if (h0.op != Op.LOAD_LOCAL) return null;
            int iv = (int) h0.arg0;
            if (fn.localTypes.get(iv).kind() != TypeKind.I64) return null;
            int limLoc = -1;
            long limConst = 0;
            if (h1.op == Op.LOAD_LOCAL) {
                if (staticOnly) return null;
                limLoc = (int) h1.arg0;
                if (fn.localTypes.get(limLoc).kind() != TypeKind.I64) return null;
            } else if (h1.op == Op.PUSH_I64 && h1.arg0 >= 0 && h1.arg0 <= maxAddBound) {
                limConst = h1.arg0;
            } else return null;
            if (h2.op != Op.LT && h2.op != Op.LE) return null;
            boolean isLe = (h2.op == Op.LE);
            if (h3.op != Op.JMP_IF_FALSE || (int) h3.arg0 != pcExit) return null;

            int pcStep = -1, stepKind = -1, stepLoc = -1;
            long stepConst = 0;
            if (pcJump - 4 >= pcH + 4
                    && fn.code.get(pcJump - 4).op == Op.LOAD_LOCAL && (int) fn.code.get(pcJump - 4).arg0 == iv
                    && fn.code.get(pcJump - 2).op == Op.ADD
                    && fn.code.get(pcJump - 1).op == Op.STORE_LOCAL && (int) fn.code.get(pcJump - 1).arg0 == iv) {
                Instruction s1 = fn.code.get(pcJump - 3);
                if (s1.op == Op.PUSH_I64 && s1.arg0 >= 1 && s1.arg0 <= 127) {
                    pcStep = pcJump - 4; stepKind = 0; stepConst = s1.arg0;
                } else if (!staticOnly && s1.op == Op.LOAD_LOCAL && fn.localTypes.get((int) s1.arg0).kind() == TypeKind.I64) {
                    pcStep = pcJump - 4; stepKind = 1; stepLoc = (int) s1.arg0;
                }
            } else if (!staticOnly && pcJump - 6 >= pcH + 4
                    && fn.code.get(pcJump - 6).op == Op.LOAD_LOCAL && (int) fn.code.get(pcJump - 6).arg0 == iv
                    && fn.code.get(pcJump - 3).op == Op.MUL
                    && fn.code.get(pcJump - 2).op == Op.ADD
                    && fn.code.get(pcJump - 1).op == Op.STORE_LOCAL && (int) fn.code.get(pcJump - 1).arg0 == iv) {
                Instruction m0 = fn.code.get(pcJump - 5), m1 = fn.code.get(pcJump - 4);
                if (m0.op == Op.PUSH_I64 && m0.arg0 >= 1 && m0.arg0 <= 8
                        && m1.op == Op.LOAD_LOCAL && fn.localTypes.get((int) m1.arg0).kind() == TypeKind.I64) {
                    pcStep = pcJump - 6; stepKind = 2; stepConst = m0.arg0; stepLoc = (int) m1.arg0;
                } else if (m1.op == Op.PUSH_I64 && m1.arg0 >= 1 && m1.arg0 <= 8
                        && m0.op == Op.LOAD_LOCAL && fn.localTypes.get((int) m0.arg0).kind() == TypeKind.I64) {
                    pcStep = pcJump - 6; stepKind = 2; stepConst = m1.arg0; stepLoc = (int) m0.arg0;
                }
            }
            if (pcStep < 0) return null;
            if (!staticOnly && (pcStep - (pcH + 4)) > MAX_VERSIONED_BODY_INS) return null;

            boolean hasInnerLoop = false;
            boolean headerTargetedOutside = false;
            for (int[] je : allJumps) {
                int i = je[0], t = je[1];
                boolean inside = (i >= pcH && i <= pcJump);
                if (!inside) {
                    if (t > pcH && t <= pcJump) return null;
                    if (t == pcH) headerTargetedOutside = true;
                } else if (i != pcH + 3 && i != pcJump) {
                    if (t <= i) {
                        if (!allowInnerLoops) return null;
                        if (t < pcH + 4 || t >= pcStep) return null;
                        hasInnerLoop = true;
                    }
                    if (t != pcExit && (t < pcH + 4 || t > pcStep)) return null;
                    if (t >= pcH + 4 && t <= pcStep) {
                        FrameState tst = states[t];
                        if (tst == null || !tst.stack.isEmpty()) return null;
                    }
                }
            }

            boolean hasVecOp = false;
            boolean hasDirectIvVecUse = false;
            Set<Integer> storedInBody = new HashSet<>();
            int[] loopLocalLoads = new int[totalLocalLoads.length];
            for (int i = pcH; i <= pcJump; i++) {
                Instruction ins = fn.code.get(i);
                if (ins.op == Op.LOAD_LOCAL) {
                    int l = (int) ins.arg0;
                    if (l >= 0 && l < loopLocalLoads.length) loopLocalLoads[l]++;
                }
            }
            for (int i = pcH + 4; i < pcStep; i++) {
                Instruction ins = fn.code.get(i);
                switch (ins.op) {
                    case INVOKE, RET, RET_VOID, MARK, RESET, ALLOC_STRUCT, ALLOC_STRUCT_RAW, COPY_STRUCT,
                         VEC_OPEN_I64, VEC_OPEN_F64, VEC_OPEN_STRUCT,
                         VEC_RESUME_I64, VEC_RESUME_F64, VEC_RESUME_STRUCT,
                         VEC_PUSH_I64, VEC_PUSH_F64, VEC_PUSH_STRUCT, VEC_EMPLACE_STRUCT, VEC_CLOSE,
                         STR_CONCAT, STR_LEN, STR_EQ, MAP_NEW, MAP_SET, MAP_GET, MAP_LEN, MAP_DELETE,
                         UNION_PACK, UNION_TAG, UNION_UNPACK,
                         PRINT_I32, PRINT_I64, PRINT_F64, PRINT_BOOL, PRINT_STR, PRINT_VEC_I64 -> { return null; }
                    case VEC_GET_I64, VEC_SET_I64, VEC_GET_F64, VEC_SET_F64, VEC_GET_ELEM_REF -> hasVecOp = true;
                    case LOAD_LOCAL -> {
                        if ((int) ins.arg0 == iv) hasDirectIvVecUse = true;
                    }
                    case STORE_LOCAL -> {
                        int l = (int) ins.arg0;
                        if (l == iv || l == limLoc || l == stepLoc) return null;
                        storedInBody.add(l);
                    }
                    default -> {}
                }
            }
            if (!hasVecOp || (hasInnerLoop && !hasDirectIvVecUse)) return null;

            // Check if static constant-bounded in-place narrowing applies (zero guard, zero slow fallback)
            long staticStartMax = -1L;
            if (!headerTargetedOutside && limLoc < 0 && stepKind == 0) {
                if (pcH >= 2 && !isJumpTarget[pcH - 1]
                        && fn.code.get(pcH - 2).op == Op.PUSH_I64
                        && fn.code.get(pcH - 1).op == Op.STORE_LOCAL && (int) fn.code.get(pcH - 1).arg0 == iv) {
                    long c = fn.code.get(pcH - 2).arg0;
                    if (c >= 0 && c <= maxAddBound) staticStartMax = c;
                } else if (pcH >= 5 && !isJumpTarget[pcH - 4] && !isJumpTarget[pcH - 3]
                        && !isJumpTarget[pcH - 2] && !isJumpTarget[pcH - 1]
                        && fn.code.get(pcH - 5).op == Op.LOAD_LOCAL
                        && fn.code.get(pcH - 4).op == Op.PUSH_I32
                        && fn.code.get(pcH - 3).op == Op.I32_ADD
                        && fn.code.get(pcH - 2).op == Op.I32_TO_I64
                        && fn.code.get(pcH - 1).op == Op.STORE_LOCAL && (int) fn.code.get(pcH - 1).arg0 == iv) {
                    int outerLoc = (int) fn.code.get(pcH - 5).arg0;
                    long addC = fn.code.get(pcH - 4).arg0;
                    Long ob = knownBoundedI32.get(outerLoc);
                    if (ob != null && addC >= 0 && addC <= 16 && ob + addC <= maxAddBound) {
                        staticStartMax = ob + addC;
                    }
                } else if (pcH >= 3 && !isJumpTarget[pcH - 2] && !isJumpTarget[pcH - 1]
                        && fn.code.get(pcH - 3).op == Op.LOAD_LOCAL
                        && fn.code.get(pcH - 2).op == Op.I32_TO_I64
                        && fn.code.get(pcH - 1).op == Op.STORE_LOCAL && (int) fn.code.get(pcH - 1).arg0 == iv) {
                    int outerLoc = (int) fn.code.get(pcH - 3).arg0;
                    Long ob = knownBoundedI32.get(outerLoc);
                    if (ob != null && ob <= maxAddBound) staticStartMax = ob;
                }
            }
            if (staticOnly && staticStartMax < 0) return null;

            Set<Integer> candidateInv = new HashSet<>();
            Set<Integer> candidateDerived = new HashSet<>();
            Set<Integer> candidateLoopCarried = new HashSet<>();
            Map<Integer, Long> lcDeltaPerIter = new HashMap<>();

            if (!hasInnerLoop) {
                for (int l : storedInBody) {
                    if (fn.localTypes.get(l).kind() != TypeKind.I64) continue;
                    // Check if all stores to `l` in body are small constant resets or `l +/- smallConst`
                    long delta = classifyLoopCarried(fn, pcH + 4, pcStep, l, isJumpTarget);
                    if (delta >= 0 && !staticOnly) {
                        candidateLoopCarried.add(l);
                        lcDeltaPerIter.put(l, delta);
                    } else if (loopLocalLoads[l] >= totalLocalLoads[l]) {
                        candidateDerived.add(l);
                    }
                }
            }
            if (!staticOnly) {
                for (int i = pcH + 4; i < pcStep; i++) {
                    Instruction ins = fn.code.get(i);
                    if (ins.op == Op.LOAD_LOCAL) {
                        int l = (int) ins.arg0;
                        if (l != iv && !storedInBody.contains(l) && fn.localTypes.get(l).kind() == TypeKind.I64) {
                            candidateInv.add(l);
                        }
                    }
                }
            }

            Set<Integer> usedInv = new HashSet<>();
            Set<Integer> usedLoopCarried = new HashSet<>();
            boolean[] hasVarMul = {false};
            List<Instruction> fastBody = new ArrayList<>();
            List<Integer> fastTargetMap = new ArrayList<>();

            for (int round = 0; round < 3; round++) {
                usedInv.clear();
                usedLoopCarried.clear();
                hasVarMul[0] = false;
                fastBody.clear();
                fastTargetMap.clear();
                Set<Integer> badDerived = new HashSet<>();
                Set<Integer> badInv = new HashSet<>();
                Set<Integer> badLc = new HashSet<>();
                boolean ok = buildFastBody(fn, states, pcH + 4, pcStep, iv, candidateInv, candidateDerived, candidateLoopCarried,
                        usedInv, usedLoopCarried, badInv, badDerived, badLc, hasVarMul, fastBody, fastTargetMap);
                if (ok && badDerived.isEmpty() && badInv.isEmpty() && badLc.isEmpty()) {
                    int shift = hasVarMul[0] ? SHIFT_MUL : SHIFT_ADD;
                    long maxDelta = 0L;
                    for (int lc : usedLoopCarried) {
                        maxDelta = Math.max(maxDelta, lcDeltaPerIter.getOrDefault(lc, 0L));
                    }
                    while (shift > 10 && ((1L << shift) - 1L) * (1L + maxDelta) > 0x7FFF_0000L) {
                        shift--;
                    }
                    long maxBound = (1L << shift) - 1L;
                    if (limLoc < 0 && limConst > maxBound) return null;
                    boolean isStaticInPlace = staticStartMax >= 0 && staticStartMax <= maxBound
                            && usedInv.isEmpty() && usedLoopCarried.isEmpty();
                    if (staticOnly && !isStaticInPlace) return null;
                    boolean ivLiveOut = loopLocalLoads[iv] < totalLocalLoads[iv];
                    return new CountedLoop(pcH, pcStep, pcJump, iv, limLoc, limConst, isLe,
                            stepKind, stepConst, stepLoc, usedInv, candidateDerived, usedLoopCarried,
                            new ArrayList<>(fastBody), new ArrayList<>(fastTargetMap),
                            shift, isStaticInPlace, ivLiveOut);
                }
                if (badDerived.isEmpty() && badInv.isEmpty() && badLc.isEmpty()) return null;
                candidateDerived.removeAll(badDerived);
                candidateInv.removeAll(badInv);
                candidateLoopCarried.removeAll(badLc);
            }
            return null;
        }

        /**
         * Returns >= 0 (max delta per iteration) if every store to `loc` in `[startPc, endPc)` is either
         * a small constant reset (`0..32767`) or `loc +/- smallConst (1..16)` (and at least one such step exists).
         * Returns -1 otherwise.
         */
        private static long classifyLoopCarried(FunctionDef fn, int startPc, int endPc, int loc, boolean[] isJumpTarget) {
            long totalDelta = 0L;
            int stepCount = 0;
            int storeCount = 0;
            for (int pc = startPc; pc < endPc; pc++) {
                Instruction ins = fn.code.get(pc);
                if (ins.op != Op.STORE_LOCAL || (int) ins.arg0 != loc) continue;
                storeCount++;
                // Pattern B: LOAD_LOCAL loc; PUSH_I64 c (1..16); ADD/SUB; STORE_LOCAL loc
                if (pc >= startPc + 3
                        && !isJumpTarget[pc - 2] && !isJumpTarget[pc - 1] && !isJumpTarget[pc]
                        && fn.code.get(pc - 3).op == Op.LOAD_LOCAL && (int) fn.code.get(pc - 3).arg0 == loc
                        && fn.code.get(pc - 2).op == Op.PUSH_I64
                        && (fn.code.get(pc - 1).op == Op.ADD || fn.code.get(pc - 1).op == Op.SUB)) {
                    long c = fn.code.get(pc - 2).arg0;
                    if (c >= 1 && c <= 16) {
                        totalDelta += c;
                        stepCount++;
                        continue;
                    }
                }
                // Pattern A: PUSH_I64 c (0..32767); STORE_LOCAL loc
                if (pc >= startPc + 1 && !isJumpTarget[pc] && fn.code.get(pc - 1).op == Op.PUSH_I64) {
                    long c = fn.code.get(pc - 1).arg0;
                    if (c >= 0 && c <= 32767) {
                        continue;
                    }
                }
                return -1L;
            }
            return (storeCount > 0 && stepCount > 0) ? totalDelta : -1L;
        }

        private static boolean buildFastBody(
                FunctionDef fn, FrameState[] states, int startPc, int endPc, int iv,
                Set<Integer> candidateInv, Set<Integer> candidateDerived, Set<Integer> candidateLoopCarried,
                Set<Integer> usedInv, Set<Integer> usedLoopCarried,
                Set<Integer> badInv, Set<Integer> badDerived, Set<Integer> badLc,
                boolean[] hasVarMul, List<Instruction> fastBody, List<Integer> fastTargetMap
        ) {
            List<Integer> stKind = new ArrayList<>();
            List<Integer> stConstIdx = new ArrayList<>();
            List<Integer> stSrcLoc = new ArrayList<>();

            for (int pc = startPc; pc < endPc; pc++) {
                Instruction ins = fn.code.get(pc);
                FrameState fs = states[pc];
                if (fs == null) return false;
                if (fs.stack.isEmpty() && !stKind.isEmpty()) return false;

                switch (ins.op) {
                    case LOAD_LOCAL -> {
                        int l = (int) ins.arg0;
                        if (l == iv || candidateInv.contains(l) || candidateDerived.contains(l) || candidateLoopCarried.contains(l)) {
                            if (candidateInv.contains(l)) usedInv.add(l);
                            if (candidateLoopCarried.contains(l)) usedLoopCarried.add(l);
                            emitFast(fastBody, fastTargetMap, pc, new Instruction(Op.LOAD_LOCAL, -(l + 1L), 0, null));
                            int srcTag = candidateInv.contains(l) ? l : (candidateLoopCarried.contains(l) ? -(l + 2) : -1);
                            stKind.add(1); stConstIdx.add(-1); stSrcLoc.add(srcTag);
                        } else {
                            emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                            boolean isI32 = fn.localTypes.get(l).kind() == TypeKind.I32;
                            stKind.add(isI32 ? 1 : 0); stConstIdx.add(-1); stSrcLoc.add(-1);
                        }
                    }
                    case PUSH_I64 -> {
                        int idx = fastBody.size();
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                        if (ins.arg0 >= -32768L && ins.arg0 <= 32767L) { stKind.add(2); stConstIdx.add(idx); }
                        else { stKind.add(0); stConstIdx.add(-1); }
                        stSrcLoc.add(-1);
                    }
                    case PUSH_I32, PUSH_F64, PUSH_BOOL, PUSH_STR_LIT -> {
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                        stKind.add(ins.op == Op.PUSH_I32 ? 1 : 0); stConstIdx.add(-1); stSrcLoc.add(-1);
                    }
                    case POP -> {
                        if (stKind.isEmpty()) return false;
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                    }
                    case DUP -> {
                        if (stKind.isEmpty()) return false;
                        int k = stKind.get(stKind.size() - 1);
                        if (k == 2) k = 0;
                        stKind.add(k); stConstIdx.add(-1); stSrcLoc.add(-1);
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                    }
                    case I32_ADD, I32_SUB, I32_MUL, I32_DIV, I32_MOD, I32_BAND, I32_BOR, I32_BXOR, I32_SHL, I32_SHR, I32_USHR -> {
                        if (stKind.size() < 2) return false;
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                        stKind.add(1); stConstIdx.add(-1); stSrcLoc.add(-1);
                    }
                    case I32_EQ, I32_NEQ, I32_LT, I32_LE, I32_GT, I32_GE -> {
                        if (stKind.size() < 2) return false;
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                        stKind.add(0); stConstIdx.add(-1); stSrcLoc.add(-1);
                    }
                    case ADD, SUB, MUL -> {
                        if (stKind.size() < 2) return false;
                        int rk = stKind.remove(stKind.size() - 1), rci = stConstIdx.remove(stConstIdx.size() - 1), rloc = stSrcLoc.remove(stSrcLoc.size() - 1);
                        int lk = stKind.remove(stKind.size() - 1), lci = stConstIdx.remove(stConstIdx.size() - 1), lloc = stSrcLoc.remove(stSrcLoc.size() - 1);
                        boolean canI32 = (lk == 1 && rk == 1) || (lk == 1 && rk == 2) || (lk == 2 && rk == 1);
                        if (canI32) {
                            if (ins.op == Op.MUL) {
                                if (lk == 1 && rk == 1) hasVarMul[0] = true;
                                else {
                                    long cval = (lk == 2) ? fastBody.get(lci).arg0 : fastBody.get(rci).arg0;
                                    if (cval < 0 || cval > 8) hasVarMul[0] = true;
                                }
                            }
                            if (lk == 2) fastBody.set(lci, new Instruction(Op.PUSH_I32, (int) fastBody.get(lci).arg0, 0, null));
                            if (rk == 2) fastBody.set(rci, new Instruction(Op.PUSH_I32, (int) fastBody.get(rci).arg0, 0, null));
                            Op i32Op = ins.op == Op.ADD ? Op.I32_ADD : (ins.op == Op.SUB ? Op.I32_SUB : Op.I32_MUL);
                            emitFast(fastBody, fastTargetMap, pc, new Instruction(i32Op, 0, 0, null));
                            stKind.add(1); stConstIdx.add(-1); stSrcLoc.add(-1);
                        } else if (lk == 1 || rk == 1) {
                            if (lk == 1) markBadSrc(lloc, badInv, badLc);
                            if (rk == 1) markBadSrc(rloc, badInv, badLc);
                            if (rk == 1 && lk != 1) {
                                emitFast(fastBody, fastTargetMap, pc, new Instruction(Op.I32_TO_I64, 0, 0, null));
                                emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                                stKind.add(0); stConstIdx.add(-1); stSrcLoc.add(-1);
                            } else return false;
                        } else {
                            emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                            stKind.add(0); stConstIdx.add(-1); stSrcLoc.add(-1);
                        }
                    }
                    case EQ, NEQ, LT, LE, GT, GE -> {
                        if (stKind.size() < 2) return false;
                        int rk = stKind.remove(stKind.size() - 1), rci = stConstIdx.remove(stConstIdx.size() - 1), rloc = stSrcLoc.remove(stSrcLoc.size() - 1);
                        int lk = stKind.remove(stKind.size() - 1), lci = stConstIdx.remove(stConstIdx.size() - 1), lloc = stSrcLoc.remove(stSrcLoc.size() - 1);
                        boolean canI32 = (lk == 1 && rk == 1) || (lk == 1 && rk == 2) || (lk == 2 && rk == 1);
                        if (canI32) {
                            if (lk == 2) fastBody.set(lci, new Instruction(Op.PUSH_I32, (int) fastBody.get(lci).arg0, 0, null));
                            if (rk == 2) fastBody.set(rci, new Instruction(Op.PUSH_I32, (int) fastBody.get(rci).arg0, 0, null));
                            Op cmp32 = switch (ins.op) {
                                case EQ -> Op.I32_EQ; case NEQ -> Op.I32_NEQ;
                                case LT -> Op.I32_LT; case LE -> Op.I32_LE;
                                case GT -> Op.I32_GT; default -> Op.I32_GE;
                            };
                            emitFast(fastBody, fastTargetMap, pc, new Instruction(cmp32, 0, 0, null));
                        } else if (lk == 1 || rk == 1) {
                            if (lk == 1) markBadSrc(lloc, badInv, badLc);
                            if (rk == 1) markBadSrc(rloc, badInv, badLc);
                            if (rk == 1 && lk != 1) {
                                emitFast(fastBody, fastTargetMap, pc, new Instruction(Op.I32_TO_I64, 0, 0, null));
                                emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                            } else return false;
                        } else emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                        stKind.add(0); stConstIdx.add(-1); stSrcLoc.add(-1);
                    }
                    case STORE_LOCAL -> {
                        if (stKind.isEmpty()) return false;
                        int l = (int) ins.arg0;
                        int vk = stKind.remove(stKind.size() - 1), vci = stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        if (candidateDerived.contains(l) || candidateLoopCarried.contains(l)) {
                            if (vk == 2) {
                                fastBody.set(vci, new Instruction(Op.PUSH_I32, (int) fastBody.get(vci).arg0, 0, null));
                            } else if (vk != 1) {
                                if (candidateDerived.contains(l)) badDerived.add(l);
                                if (candidateLoopCarried.contains(l)) badLc.add(l);
                            }
                            if (candidateLoopCarried.contains(l)) usedLoopCarried.add(l);
                            emitFast(fastBody, fastTargetMap, pc, new Instruction(Op.STORE_LOCAL, -(l + 1L), 0, null));
                        } else {
                            if (vk == 1 && fn.localTypes.get(l).kind() != TypeKind.I32) {
                                emitFast(fastBody, fastTargetMap, pc, new Instruction(Op.I32_TO_I64, 0, 0, null));
                            }
                            emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                        }
                    }
                    case VEC_GET_I64, VEC_GET_F64, VEC_GET_ELEM_REF -> {
                        if (stKind.size() < 2) return false;
                        int ik = stKind.remove(stKind.size() - 1), ici = stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        if (ik == 2 && fastBody.get(ici).arg0 >= 0) fastBody.set(ici, new Instruction(Op.PUSH_I32, (int) fastBody.get(ici).arg0, 0, null));
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                        stKind.add(0); stConstIdx.add(-1); stSrcLoc.add(-1);
                    }
                    case VEC_SET_I64, VEC_SET_F64 -> {
                        if (stKind.size() < 3) return false;
                        int vk = stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        int ik = stKind.remove(stKind.size() - 1), ici = stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        if (ik == 2 && fastBody.get(ici).arg0 >= 0) fastBody.set(ici, new Instruction(Op.PUSH_I32, (int) fastBody.get(ici).arg0, 0, null));
                        if (vk == 1) emitFast(fastBody, fastTargetMap, pc, new Instruction(Op.I32_TO_I64, 0, 0, null));
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                    }
                    case I64_TO_F64 -> {
                        if (stKind.isEmpty()) return false;
                        int vk = stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        emitFast(fastBody, fastTargetMap, pc, new Instruction(vk == 1 ? Op.I32_TO_F64 : Op.I64_TO_F64, 0, 0, null));
                        stKind.add(0); stConstIdx.add(-1); stSrcLoc.add(-1);
                    }
                    case SET_FIELD -> {
                        if (stKind.size() < 2) return false;
                        int vk = stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        if (vk == 1) emitFast(fastBody, fastTargetMap, pc, new Instruction(Op.I32_TO_I64, 0, 0, null));
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                    }
                    case GET_FIELD, GET_SUBSTRUCT_REF, VEC_LEN, NOT, FNEG, FSQRT, FSIN, FCOS, FABS, F64_TO_I64, I32_TO_I64, I64_TO_I32, I32_TO_F64, F64_TO_I32, I32_NEG -> {
                        if (stKind.isEmpty()) return false;
                        int vk = stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        if (ins.op == Op.I64_TO_I32 && vk == 1) {
                            stKind.add(1); stConstIdx.add(-1); stSrcLoc.add(-1);
                        } else {
                            if (vk == 1 && ins.op != Op.I32_TO_I64 && ins.op != Op.I32_TO_F64 && ins.op != Op.I32_NEG) return false;
                            emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                            boolean outI32 = (ins.op == Op.I64_TO_I32 || ins.op == Op.F64_TO_I32 || ins.op == Op.I32_NEG);
                            stKind.add(outI32 ? 1 : 0); stConstIdx.add(-1); stSrcLoc.add(-1);
                        }
                    }
                    case FADD, FSUB, FMUL, FDIV, FEQ, FNEQ, FLT, FLE, FGT, FGE, AND, OR -> {
                        if (stKind.size() < 2) return false;
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                        stKind.add(0); stConstIdx.add(-1); stSrcLoc.add(-1);
                    }
                    case DIV, MOD, BAND, BOR, BXOR, SHL, SHR, USHR -> {
                        if (stKind.size() < 2) return false;
                        int rk = stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); int rloc = stSrcLoc.remove(stSrcLoc.size() - 1);
                        int lk = stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); int lloc = stSrcLoc.remove(stSrcLoc.size() - 1);
                        if (lk == 1) markBadSrc(lloc, badInv, badLc);
                        if (rk == 1) markBadSrc(rloc, badInv, badLc);
                        if (lk == 1) return false;
                        if (rk == 1) emitFast(fastBody, fastTargetMap, pc, new Instruction(Op.I32_TO_I64, 0, 0, null));
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                        stKind.add(0); stConstIdx.add(-1); stSrcLoc.add(-1);
                    }
                    case NEG -> {
                        if (stKind.isEmpty()) return false;
                        int vk = stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        if (vk == 1) emitFast(fastBody, fastTargetMap, pc, new Instruction(Op.I32_TO_I64, 0, 0, null));
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                        stKind.add(0); stConstIdx.add(-1); stSrcLoc.add(-1);
                    }
                    case JMP -> emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                    case JMP_IF_FALSE -> {
                        if (stKind.isEmpty()) return false;
                        stKind.remove(stKind.size() - 1); stConstIdx.remove(stConstIdx.size() - 1); stSrcLoc.remove(stSrcLoc.size() - 1);
                        emitFast(fastBody, fastTargetMap, pc, copyIns(ins));
                    }
                    default -> { return false; }
                }
            }
            return stKind.isEmpty();
        }

        private static void markBadSrc(int srcTag, Set<Integer> badInv, Set<Integer> badLc) {
            if (srcTag >= 0) badInv.add(srcTag);
            else if (srcTag <= -2) badLc.add(-srcTag - 2);
        }

        private static void emitFast(List<Instruction> fastBody, List<Integer> fastTargetMap, int origPc, Instruction ins) {
            fastTargetMap.add(origPc);
            fastBody.add(ins);
        }
    }
}
