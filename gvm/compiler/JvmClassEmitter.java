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
    private static final String ARENA_INTERNAL = "gvm/runtime/GvmArena";
    private static final String ARENA_DESC = "L" + ARENA_INTERNAL + ";";
    private static final String MANAGED_INTERNAL = "gvm/runtime/GvmManaged";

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
    private static final int OP_POP2 = 0x58;
    private static final int OP_DUP = 0x59;
    private static final int OP_DUP2 = 0x5C;
    private static final int OP_SWAP = 0x5F;
    private static final int OP_IADD = 0x60;
    private static final int OP_LADD = 0x61;
    private static final int OP_DADD = 0x63;
    private static final int OP_LSUB = 0x65;
    private static final int OP_DSUB = 0x67;
    private static final int OP_LMUL = 0x69;
    private static final int OP_DMUL = 0x6B;
    private static final int OP_LDIV = 0x6D;
    private static final int OP_DDIV = 0x6F;
    private static final int OP_LREM = 0x71;
    private static final int OP_LNEG = 0x75;
    private static final int OP_DNEG = 0x77;
    private static final int OP_LAND = 0x7F;
    private static final int OP_LOR = 0x81;
    private static final int OP_I2L = 0x85;
    private static final int OP_L2I = 0x88;
    private static final int OP_L2D = 0x8A;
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

        private int add(String key, int slots, Writer w) {
            Integer existing = cache.get(key);
            if (existing != null) return existing;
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

        @FunctionalInterface
        private interface Writer { void write(DataOutputStream d) throws IOException; }

        int utf8(String s) {
            return add("U:" + s, 1, d -> {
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
            int ni = utf8(internalName);
            return add("C:" + internalName, 1, d -> { d.writeByte(7); d.writeShort(ni); });
        }

        int string(String s) {
            int ui = utf8(s);
            return add("S:" + s, 1, d -> { d.writeByte(8); d.writeShort(ui); });
        }

        int nat(String name, String desc) {
            int ni = utf8(name);
            int di = utf8(desc);
            return add("N:" + name + ":" + desc, 1, d -> { d.writeByte(12); d.writeShort(ni); d.writeShort(di); });
        }

        int fieldref(String cls, String name, String desc) {
            int ci = cls(cls);
            int nti = nat(name, desc);
            return add("F:" + cls + "." + name + ":" + desc, 1, d -> { d.writeByte(9); d.writeShort(ci); d.writeShort(nti); });
        }

        int methodref(String cls, String name, String desc) {
            int ci = cls(cls);
            int nti = nat(name, desc);
            return add("M:" + cls + "." + name + ":" + desc, 1, d -> { d.writeByte(10); d.writeShort(ci); d.writeShort(nti); });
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
        if (vt.kind() == TypeKind.F64) return "D";
        return "J";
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

    private void computeAllocatingFunctions() {
        int n = module.functions.size();
        fnAllocates = new boolean[n];
        for (int i = 0; i < n; i++) {
            for (Instruction ins : module.functions.get(i).code) {
                switch (ins.op) {
                    case ALLOC_STRUCT, VEC_OPEN_I64, VEC_OPEN_F64, VEC_OPEN_STRUCT,
                         VEC_PUSH_I64, VEC_PUSH_F64, VEC_PUSH_STRUCT, VEC_EMPLACE_STRUCT,
                         STR_CONCAT, MAP_NEW, UNION_PACK -> fnAllocates[i] = true;
                    default -> {}
                }
            }
        }
        boolean changed;
        do {
            changed = false;
            for (int i = 0; i < n; i++) {
                if (fnAllocates[i]) continue;
                for (Instruction ins : module.functions.get(i).code) {
                    if (ins.op == Op.INVOKE && fnAllocates[(int) ins.arg0]) {
                        fnAllocates[i] = true;
                        changed = true;
                        break;
                    }
                }
            }
        } while (changed);
    }

    public byte[] emitClassBytes() {
        Verifier.verifyModule(module);
        computeAllocatingFunctions();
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
        for (FunctionDef fn : module.functions) {
            emitInternalFunction(fn);
            maybeEmitPublicBridge(fn);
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

    private Map<Integer, int[]> computeStackParamSrc(FunctionDef fn, Map<Integer, FrameState> states, boolean[] paramNeverStored) {
        int nParams = fn.paramTypes.size();
        Map<Integer, int[]> res = new HashMap<>();
        ArrayDeque<Integer> wl = new ArrayDeque<>();
        res.put(0, new int[0]);
        wl.add(0);
        while (!wl.isEmpty()) {
            int pc = wl.removeFirst();
            int[] cur = res.get(pc);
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
                case PUSH_I64, PUSH_F64, PUSH_BOOL, PUSH_STR_LIT, ALLOC_STRUCT,
                     VEC_OPEN_I64, VEC_OPEN_F64, VEC_OPEN_STRUCT, MAP_NEW, VEC_EMPLACE_STRUCT -> push = 1;
                case POP, STORE_LOCAL, JMP_IF_FALSE, VEC_RESUME_I64, VEC_RESUME_F64, VEC_RESUME_STRUCT,
                     VEC_PUSH_I64, VEC_PUSH_F64, VEC_PUSH_STRUCT,
                     PRINT_I64, PRINT_F64, PRINT_BOOL, PRINT_STR, PRINT_VEC_I64, RET -> pop = 1;
                case NEG, NOT, FNEG, FSQRT, FSIN, FCOS, FABS, I64_TO_F64, F64_TO_I64, GET_FIELD, GET_SUBSTRUCT_REF,
                     VEC_LEN, STR_LEN, MAP_LEN, UNION_PACK, UNION_TAG, UNION_UNPACK -> { pop = 1; push = 1; }
                case ADD, SUB, MUL, DIV, MOD, EQ, NEQ, LT, LE, GT, GE, AND, OR,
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
            List<Integer> succs = switch (ins.op) {
                case JMP -> List.of((int) ins.arg0);
                case JMP_IF_FALSE -> List.of(pc + 1, (int) ins.arg0);
                case RET, RET_VOID -> List.of();
                default -> (pc + 1 < fn.code.size()) ? List.of(pc + 1) : List.of();
            };
            for (int spc : succs) {
                if (!states.containsKey(spc)) continue;
                int[] prev = res.get(spc);
                if (prev == null) {
                    res.put(spc, next);
                    wl.add(spc);
                } else {
                    boolean changed = false;
                    int len = Math.min(prev.length, next.length);
                    int[] merged = prev;
                    for (int k = 0; k < len; k++) {
                        if (prev[k] != next[k] && prev[k] != -1) {
                            if (merged == prev) merged = Arrays.copyOf(prev, prev.length);
                            merged[k] = -1;
                            changed = true;
                        }
                    }
                    if (changed) {
                        res.put(spc, merged);
                        wl.add(spc);
                    }
                }
            }
        }
        return res;
    }

    private void emitInternalFunction(FunctionDef fn) {
        Map<Integer, FrameState> states = Verifier.analyzeFunction(module, fn);
        int fnIdx = module.functions.indexOf(fn);
        boolean thisFnAllocates = fnIdx >= 0 && fnAllocates[fnIdx];
        int nParams = fn.paramTypes.size();
        int rtSlot = 2 * nParams + fn.numRegions;

        // Optimization #2: Hoist ByteBuffer per accessed region into a JVM local variable
        // Optimization #2b: Defer open-vector header length writes until VEC_CLOSE when no read/call observes the open vector
        boolean[] regionAccessed = new boolean[fn.numRegions];
        boolean[] deferVecLenFlush = new boolean[fn.numRegions];
        boolean[] paramNeverStored = new boolean[nParams];
        Arrays.fill(deferVecLenFlush, true);
        Arrays.fill(paramNeverStored, true);
        boolean usesOnlySeg = !thisFnAllocates && fn.arenaRegion < 0 && !fn.name.equals("main");
        boolean hasSelfCall = false;
        for (int i = 0; i < fn.code.size(); i++) {
            Instruction ins = fn.code.get(i);
            FrameState st = states.get(i);
            if (st == null) continue;
            switch (ins.op) {
                case STORE_LOCAL -> {
                    int idx = (int) ins.arg0;
                    if (idx >= 0 && idx < nParams) paramNeverStored[idx] = false;
                }
                case GET_FIELD -> {
                    ValueType vt = st.stack.get(st.stack.size() - 1).vtype();
                    int r = vt.region();
                    if (r >= 0 && r < fn.numRegions) regionAccessed[r] = true;
                    else usesOnlySeg = false;
                }
                case VEC_LEN -> {
                    ValueType vt = st.stack.get(st.stack.size() - 1).vtype();
                    int r = vt.region();
                    if (r >= 0 && r < fn.numRegions) {
                        regionAccessed[r] = true;
                        if (st.openVecs[r] != null) deferVecLenFlush[r] = false;
                    } else {
                        usesOnlySeg = false;
                    }
                }
                case SET_FIELD -> {
                    ValueType vt = st.stack.get(st.stack.size() - 2).vtype();
                    int r = vt.region();
                    if (r >= 0 && r < fn.numRegions) regionAccessed[r] = true;
                    else usesOnlySeg = false;
                }
                case VEC_GET_I64, VEC_GET_F64, VEC_GET_ELEM_REF -> {
                    ValueType vt = st.stack.get(st.stack.size() - 2).vtype();
                    int r = vt.region();
                    if (r >= 0 && r < fn.numRegions) {
                        regionAccessed[r] = true;
                        if (st.openVecs[r] != null) deferVecLenFlush[r] = false;
                    } else {
                        usesOnlySeg = false;
                    }
                }
                case VEC_SET_I64, VEC_SET_F64 -> {
                    ValueType vt = st.stack.get(st.stack.size() - 3).vtype();
                    int r = vt.region();
                    if (r >= 0 && r < fn.numRegions) {
                        regionAccessed[r] = true;
                        if (st.openVecs[r] != null) deferVecLenFlush[r] = false;
                    } else {
                        usesOnlySeg = false;
                    }
                }
                case PRINT_VEC_I64 -> {
                    ValueType vt = st.stack.get(st.stack.size() - 1).vtype();
                    int r = vt.region();
                    if (r >= 0 && r < fn.numRegions && st.openVecs[r] != null) deferVecLenFlush[r] = false;
                    usesOnlySeg = false;
                }
                case INVOKE -> {
                    for (int cr : ins.regionMap) {
                        if (cr >= 0 && cr < fn.numRegions && st.openVecs[cr] != null) deferVecLenFlush[cr] = false;
                    }
                    int calleeIdx = (int) ins.arg0;
                    if (calleeIdx == fnIdx) {
                        hasSelfCall = true;
                        for (int r = 0; r < ins.regionMap.length; r++) {
                            if (ins.regionMap[r] != r) usesOnlySeg = false;
                        }
                    } else {
                        usesOnlySeg = false;
                    }
                }
                case RET, RET_VOID -> {
                    for (int r = 0; r < fn.numRegions; r++) {
                        if (st.openVecs[r] != null) deferVecLenFlush[r] = false;
                    }
                }
                case MARK, RESET, ALLOC_STRUCT, COPY_STRUCT,
                     VEC_OPEN_I64, VEC_OPEN_F64, VEC_OPEN_STRUCT,
                     VEC_RESUME_I64, VEC_RESUME_F64, VEC_RESUME_STRUCT,
                     VEC_PUSH_I64, VEC_PUSH_F64, VEC_PUSH_STRUCT, VEC_EMPLACE_STRUCT, VEC_CLOSE,
                     STR_CONCAT, STR_LEN, STR_EQ, MAP_NEW, MAP_SET, MAP_GET, MAP_LEN, MAP_DELETE,
                     UNION_PACK, UNION_TAG, PRINT_I64, PRINT_F64, PRINT_BOOL, PRINT_STR -> usesOnlySeg = false;
                default -> {}
            }
        }

        // Optimization #5: Hoist immutable ArrayList parameter lengths into CPU registers for non-allocating functions
        Map<Integer, int[]> paramSrcMap = !thisFnAllocates ? computeStackParamSrc(fn, states, paramNeverStored) : Map.of();
        List<Integer> accessedRegionList = new ArrayList<>();
        for (int r = 0; r < fn.numRegions; r++) {
            if (regionAccessed[r]) accessedRegionList.add(r);
        }
        List<Integer> hoistedVecParamList = new ArrayList<>();
        if (!thisFnAllocates) {
            for (int p = 0; p < nParams; p++) {
                ValueType pt = fn.paramTypes.get(p);
                if (paramNeverStored[p] && pt.isRefVec() && pt.region() >= 0 && pt.region() < fn.numRegions && regionAccessed[pt.region()]) {
                    hoistedVecParamList.add(p);
                }
            }
        }

        // Optimization #6: Self-recursive pure non-allocating fast path (`_gvm$fn$fast`) passing ByteBuffer & vecLen directly
        boolean emitSelfRecFast = usesOnlySeg && hasSelfCall && !accessedRegionList.isEmpty();
        if (emitSelfRecFast && !hoistedVecParamList.isEmpty()) {
            for (int i = 0; i < fn.code.size(); i++) {
                Instruction ins = fn.code.get(i);
                if (ins.op == Op.INVOKE && (int) ins.arg0 == fnIdx) {
                    int[] src = paramSrcMap.get(i);
                    if (src == null || src.length < nParams) {
                        emitSelfRecFast = false;
                        break;
                    }
                    int base = src.length - nParams;
                    for (int p : hoistedVecParamList) {
                        if (src[base + p] != p) {
                            emitSelfRecFast = false;
                            break;
                        }
                    }
                    if (!emitSelfRecFast) break;
                }
            }
        }

        int[] segSlot = new int[fn.numRegions];
        Arrays.fill(segSlot, -1);
        int[] vecLenSlot = new int[nParams];
        Arrays.fill(vecLenSlot, -1);

        int localVarStart;
        int totalLocals;
        String fastName = "_gvm$" + fn.name + "$fast";
        String fastDesc = null;

        if (emitSelfRecFast) {
            StringBuilder fsb = new StringBuilder("(");
            for (ValueType pt : fn.paramTypes) fsb.append(gvmJvmType(pt));
            int slot = 2 * nParams;
            for (int r : accessedRegionList) {
                segSlot[r] = slot++;
                fsb.append(SEG_DESC);
            }
            for (int p : hoistedVecParamList) {
                vecLenSlot[p] = slot;
                slot += 2;
                fsb.append("J");
            }
            fsb.append(')');
            fsb.append(fn.returnTypes.isEmpty() ? "V" : gvmJvmType(fn.returnTypes.get(0)));
            fastDesc = fsb.toString();
            localVarStart = slot;
            totalLocals = localVarStart + 2 * (fn.localTypes.size() - nParams);

            // Emit tiny entry stub `_gvm$fn` that loads hoisted ByteBuffers & vecLens ONCE and delegates to `$fast`
            CodeBuf stub = new CodeBuf(cp);
            int stubNext = rtSlot + 1;
            int[] stubSegSlots = new int[fn.numRegions];
            Arrays.fill(stubSegSlots, -1);
            for (int r : accessedRegionList) {
                stubSegSlots[r] = stubNext++;
                stub.varOp(OP_ALOAD, rtSlot);
                stub.getfield(RT_INTERNAL, "stacks", "[" + SEG_DESC);
                stub.varOp(OP_ILOAD, 2 * nParams + r);
                stub.u1(OP_AALOAD);
                stub.varOp(OP_ASTORE, stubSegSlots[r]);
            }
            for (int p = 0; p < nParams; p++) {
                stub.varOp(fn.paramTypes.get(p).kind() == TypeKind.F64 ? OP_DLOAD : OP_LLOAD, 2 * p);
            }
            for (int r : accessedRegionList) {
                stub.varOp(OP_ALOAD, stubSegSlots[r]);
            }
            for (int p : hoistedVecParamList) {
                int r = fn.paramTypes.get(p).region();
                stub.varOp(OP_ALOAD, stubSegSlots[r]);
                stub.varOp(OP_LLOAD, 2 * p);
                stub.u1(OP_L2I);
                stub.invokevirtual("java/nio/ByteBuffer", "getLong", "(I)J");
            }
            stub.invokestatic(className, fastName, fastDesc);
            if (fn.returnTypes.isEmpty()) stub.u1(OP_RETURN);
            else stub.u1(fn.returnTypes.get(0).kind() == TypeKind.F64 ? OP_DRETURN : OP_LRETURN);
            methods.add(new MethodRec(
                    ACC_PUBLIC | ACC_STATIC,
                    "_gvm$" + fn.name,
                    internalFnDesc(fn),
                    stub.toBytes(),
                    Math.max(16, 2 * nParams + accessedRegionList.size() + 2 * hoistedVecParamList.size() + 6),
                    stubNext + 2
            ));
        } else {
            localVarStart = rtSlot + 1;
            totalLocals = localVarStart + 2 * (fn.localTypes.size() - nParams);
            for (int r : accessedRegionList) {
                segSlot[r] = totalLocals++;
            }
            for (int p : hoistedVecParamList) {
                vecLenSlot[p] = totalLocals;
                totalLocals += 2;
            }
        }

        int maxGvmStack = 0;
        for (FrameState fs : states.values()) maxGvmStack = Math.max(maxGvmStack, fs.stack.size());
        int maxJvmStack = Math.max(16, maxGvmStack * 2 + 24);

        Set<Integer> jumpTargets = new HashSet<>();
        for (Instruction ins : fn.code) {
            if (ins.op == Op.JMP || ins.op == Op.JMP_IF_FALSE) jumpTargets.add((int) ins.arg0);
        }

        CodeBuf cb = new CodeBuf(cp);
        if (!emitSelfRecFast) {
            // Load hoisted ByteBuffer locals once at function entry
            for (int r : accessedRegionList) {
                if (!thisFnAllocates) {
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.getfield(RT_INTERNAL, "stacks", "[" + SEG_DESC);
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.u1(OP_AALOAD);
                    cb.varOp(OP_ASTORE, segSlot[r]);
                } else {
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "stackSeg", "(I" + RT_DESC + ")" + SEG_DESC);
                    cb.varOp(OP_ASTORE, segSlot[r]);
                }
            }
            // Hoist immutable vector lengths once at function entry
            for (int p : hoistedVecParamList) {
                int r = fn.paramTypes.get(p).region();
                cb.varOp(OP_ALOAD, segSlot[r]);
                cb.varOp(OP_LLOAD, 2 * p);
                cb.u1(OP_L2I);
                cb.invokevirtual("java/nio/ByteBuffer", "getLong", "(I)J");
                cb.varOp(OP_LSTORE, vecLenSlot[p]);
            }
        }

        int[] pcOffsets = new int[fn.code.size()];
        List<int[]> patchSites4 = new ArrayList<>();
        List<int[]> patchSites2 = new ArrayList<>();

        int pc = 0;
        int nCode = fn.code.size();
        while (pc < nCode) {
            Instruction ins = fn.code.get(pc);
            pcOffsets[pc] = cb.pos();
            FrameState st = states.get(pc);
            if (st == null) { pc++; continue; }
            int[] srcStack = paramSrcMap.get(pc);

            // Optimization #3a: Peephole fusion of VEC_GET_ELEM_REF + GET_FIELD (using hoisted ByteBuffer & vecLen)
            if (ins.op == Op.VEC_GET_ELEM_REF
                    && pc + 1 < nCode
                    && !jumpTargets.contains(pc + 1)
                    && fn.code.get(pc + 1).op == Op.GET_FIELD) {
                Instruction nxt = fn.code.get(pc + 1);
                StructDef sd = module.structs.get((int) ins.arg0);
                ValueType ft = sd.fields.get((int) nxt.arg0).vtype;
                ValueType vecVt = st.stack.get(st.stack.size() - 2).vtype();
                int r = vecVt.region();
                int vecParam = (srcStack != null && srcStack.length >= 2) ? srcStack[srcStack.length - 2] : -1;
                cb.pushInt(sd.byteSize);
                cb.pushInt(nxt.arg1);
                if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                    cb.varOp(OP_ALOAD, segSlot[r]);
                    if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                        cb.varOp(OP_LLOAD, vecLenSlot[vecParam]);
                        if (ft.kind() == TypeKind.F64) {
                            cb.invokestatic(RT_INTERNAL, "vecGetStructFieldF64Len", "(JJII" + SEG_DESC + "J)D");
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecGetStructFieldLen", "(JJII" + SEG_DESC + "J)J");
                        }
                    } else if (ft.kind() == TypeKind.F64) {
                        cb.invokestatic(RT_INTERNAL, "vecGetStructFieldF64Seg", "(JJII" + SEG_DESC + ")D");
                    } else {
                        cb.invokestatic(RT_INTERNAL, "vecGetStructFieldSeg", "(JJII" + SEG_DESC + ")J");
                    }
                } else {
                    cb.varOp(OP_ALOAD, rtSlot);
                    if (ft.kind() == TypeKind.F64) {
                        cb.invokestatic(RT_INTERNAL, "vecGetStructFieldF64", "(JJII" + RT_DESC + ")D");
                    } else {
                        cb.invokestatic(RT_INTERNAL, "vecGetStructField", "(JJII" + RT_DESC + ")J");
                    }
                }
                pc += 2;
                continue;
            }

            // Optimization #3b: Peephole fusion of VEC_GET_ELEM_REF + simple value push + SET_FIELD
            if (ins.op == Op.VEC_GET_ELEM_REF
                    && pc + 2 < nCode
                    && !jumpTargets.contains(pc + 1)
                    && !jumpTargets.contains(pc + 2)
                    && fn.code.get(pc + 2).op == Op.SET_FIELD) {
                Instruction valIns = fn.code.get(pc + 1);
                if (valIns.op == Op.PUSH_I64 || valIns.op == Op.PUSH_F64 || valIns.op == Op.PUSH_BOOL || valIns.op == Op.LOAD_LOCAL) {
                    Instruction setIns = fn.code.get(pc + 2);
                    StructDef sd = module.structs.get((int) ins.arg0);
                    ValueType vecVt = st.stack.get(st.stack.size() - 2).vtype();
                    int r = vecVt.region();
                    int vecParam = (srcStack != null && srcStack.length >= 2) ? srcStack[srcStack.length - 2] : -1;
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        boolean isF64 = false;
                        switch (valIns.op) {
                            case PUSH_I64 -> cb.pushLong(valIns.arg0);
                            case PUSH_F64 -> { cb.pushDouble(Double.longBitsToDouble(valIns.arg0)); isF64 = true; }
                            case PUSH_BOOL -> cb.pushLong(valIns.arg0 != 0 ? 1L : 0L);
                            case LOAD_LOCAL -> {
                                int lidx = (int) valIns.arg0;
                                int lslot = lidx < nParams ? 2 * lidx : localVarStart + 2 * (lidx - nParams);
                                isF64 = fn.localTypes.get(lidx).kind() == TypeKind.F64;
                                cb.varOp(isF64 ? OP_DLOAD : OP_LLOAD, lslot);
                            }
                            default -> {}
                        }
                        cb.pushInt(sd.byteSize);
                        cb.pushInt(setIns.arg1);
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                            cb.varOp(OP_LLOAD, vecLenSlot[vecParam]);
                            if (isF64) {
                                cb.invokestatic(RT_INTERNAL, "vecSetStructFieldF64Len", "(JJDII" + SEG_DESC + "J)V");
                            } else {
                                cb.invokestatic(RT_INTERNAL, "vecSetStructFieldLen", "(JJJII" + SEG_DESC + "J)V");
                            }
                        } else if (isF64) {
                            cb.invokestatic(RT_INTERNAL, "vecSetStructFieldF64Seg", "(JJDII" + SEG_DESC + ")V");
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecSetStructFieldSeg", "(JJJII" + SEG_DESC + ")V");
                        }
                        pc += 3;
                        continue;
                    }
                }
            }

            // Optimization #3c: Fuse compare + JMP_IF_FALSE directly into single LCMP/DCMP + IFxx (4B vs 21B!)
            if (pc + 1 < nCode
                    && !jumpTargets.contains(pc + 1)
                    && fn.code.get(pc + 1).op == Op.JMP_IF_FALSE) {
                int targetPc = (int) fn.code.get(pc + 1).arg0;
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
                case PUSH_I64 -> cb.pushLong(ins.arg0);
                case PUSH_F64 -> cb.pushDouble(Double.longBitsToDouble(ins.arg0));
                case PUSH_BOOL -> cb.pushLong(ins.arg0 != 0 ? 1L : 0L);
                case POP -> cb.u1(OP_POP2);
                case DUP -> cb.u1(OP_DUP2);
                case LOAD_LOCAL -> {
                    int idx = (int) ins.arg0;
                    int slot = idx < nParams ? 2 * idx : localVarStart + 2 * (idx - nParams);
                    cb.varOp(fn.localTypes.get(idx).kind() == TypeKind.F64 ? OP_DLOAD : OP_LLOAD, slot);
                }
                case STORE_LOCAL -> {
                    int idx = (int) ins.arg0;
                    int slot = idx < nParams ? 2 * idx : localVarStart + 2 * (idx - nParams);
                    cb.varOp(fn.localTypes.get(idx).kind() == TypeKind.F64 ? OP_DSTORE : OP_LSTORE, slot);
                }
                case ADD -> cb.u1(OP_LADD);
                case SUB -> cb.u1(OP_LSUB);
                case MUL -> cb.u1(OP_LMUL);
                case DIV -> cb.u1(OP_LDIV);
                case MOD -> cb.u1(OP_LREM);
                case NEG -> cb.u1(OP_LNEG);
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
                    cb.varOp(OP_ILOAD, 2 * nParams + (int) ins.arg0);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "mark", "(I" + RT_DESC + ")V");
                }
                case RESET -> {
                    cb.varOp(OP_ILOAD, 2 * nParams + (int) ins.arg0);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "reset", "(I" + RT_DESC + ")V");
                }
                case ALLOC_STRUCT -> {
                    int r = (int) ins.arg0;
                    int sz = module.structs.get(ins.arg1).byteSize;
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "allocStruct", "(II" + RT_DESC + ")J");
                    reloadSegIfHoisted(cb, fn, r, nParams, rtSlot, segSlot);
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
                        if (ft.kind() == TypeKind.F64) cb.invokestatic(RT_INTERNAL, "getFieldF64", "(JI" + RT_DESC + ")D");
                        else cb.invokestatic(RT_INTERNAL, "getField", "(JI" + RT_DESC + ")J");
                    }
                }
                case SET_FIELD -> {
                    ValueType refVt = st.stack.get(st.stack.size() - 2).vtype();
                    ValueType valVt = st.stack.get(st.stack.size() - 1).vtype();
                    int r = refVt.region();
                    cb.pushInt(ins.arg1);
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (valVt.kind() == TypeKind.F64) cb.invokestatic(RT_INTERNAL, "setFieldF64Seg", "(JDI" + SEG_DESC + ")V");
                        else cb.invokestatic(RT_INTERNAL, "setFieldSeg", "(JJI" + SEG_DESC + ")V");
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        if (valVt.kind() == TypeKind.F64) cb.invokestatic(RT_INTERNAL, "setFieldF64", "(JDI" + RT_DESC + ")V");
                        else cb.invokestatic(RT_INTERNAL, "setField", "(JJI" + RT_DESC + ")V");
                    }
                }
                case GET_SUBSTRUCT_REF -> {
                    if (ins.arg1 != 0) { cb.pushLong(ins.arg1); cb.u1(OP_LADD); }
                }
                case COPY_STRUCT -> {
                    int sz = module.structs.get((int) ins.arg0).byteSize;
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "copyStruct", "(JJI" + RT_DESC + ")V");
                }
                case VEC_OPEN_I64, VEC_OPEN_F64, VEC_OPEN_STRUCT -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecOpen", "(I" + RT_DESC + ")J");
                    reloadSegIfHoisted(cb, fn, r, nParams, rtSlot, segSlot);
                }
                case VEC_RESUME_I64, VEC_RESUME_F64 -> {
                    cb.varOp(OP_ILOAD, 2 * nParams + (int) ins.arg0);
                    cb.pushInt(8);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecResume", "(JII" + RT_DESC + ")V");
                }
                case VEC_RESUME_STRUCT -> {
                    int sz = module.structs.get(ins.arg1).byteSize;
                    cb.varOp(OP_ILOAD, 2 * nParams + (int) ins.arg0);
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecResume", "(JII" + RT_DESC + ")V");
                }
                case VEC_PUSH_I64 -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, deferVecLenFlush[r] ? "vecPushI64NoFlush" : "vecPushI64", "(JI" + RT_DESC + ")V");
                    reloadSegIfHoisted(cb, fn, r, nParams, rtSlot, segSlot);
                }
                case VEC_PUSH_F64 -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, deferVecLenFlush[r] ? "vecPushF64NoFlush" : "vecPushF64", "(DI" + RT_DESC + ")V");
                    reloadSegIfHoisted(cb, fn, r, nParams, rtSlot, segSlot);
                }
                case VEC_PUSH_STRUCT -> {
                    int r = (int) ins.arg0;
                    int sz = module.structs.get(ins.arg1).byteSize;
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecPushStruct", "(JII" + RT_DESC + ")V");
                    reloadSegIfHoisted(cb, fn, r, nParams, rtSlot, segSlot);
                }
                case VEC_EMPLACE_STRUCT -> {
                    int r = (int) ins.arg0;
                    int sz = module.structs.get(ins.arg1).byteSize;
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.pushInt(sz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, deferVecLenFlush[r] ? "vecEmplaceStructNoFlush" : "vecEmplaceStruct", "(II" + RT_DESC + ")J");
                    reloadSegIfHoisted(cb, fn, r, nParams, rtSlot, segSlot);
                }
                case VEC_CLOSE -> {
                    cb.varOp(OP_ILOAD, 2 * nParams + (int) ins.arg0);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "vecClose", "(I" + RT_DESC + ")V");
                }
                case VEC_LEN -> {
                    int r = st.stack.get(st.stack.size() - 1).vtype().region();
                    int vecParam = (srcStack != null && srcStack.length >= 1) ? srcStack[srcStack.length - 1] : -1;
                    if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                        cb.u1(OP_POP2);
                        cb.varOp(OP_LLOAD, vecLenSlot[vecParam]);
                    } else if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.u1(OP_L2I);
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        cb.u1(OP_SWAP);
                        cb.invokevirtual("java/nio/ByteBuffer", "getLong", "(I)J");
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecLen", "(J" + RT_DESC + ")J");
                    }
                }
                case VEC_GET_I64 -> {
                    int r = st.stack.get(st.stack.size() - 2).vtype().region();
                    int vecParam = (srcStack != null && srcStack.length >= 2) ? srcStack[srcStack.length - 2] : -1;
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                            cb.varOp(OP_LLOAD, vecLenSlot[vecParam]);
                            cb.invokestatic(RT_INTERNAL, "vecGetI64Len", "(JJ" + SEG_DESC + "J)J");
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecGetI64Seg", "(JJ" + SEG_DESC + ")J");
                        }
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecGetI64", "(JJ" + RT_DESC + ")J");
                    }
                }
                case VEC_SET_I64 -> {
                    int r = st.stack.get(st.stack.size() - 3).vtype().region();
                    int vecParam = (srcStack != null && srcStack.length >= 3) ? srcStack[srcStack.length - 3] : -1;
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                            cb.varOp(OP_LLOAD, vecLenSlot[vecParam]);
                            cb.invokestatic(RT_INTERNAL, "vecSetI64Len", "(JJJ" + SEG_DESC + "J)V");
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecSetI64Seg", "(JJJ" + SEG_DESC + ")V");
                        }
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecSetI64", "(JJJ" + RT_DESC + ")V");
                    }
                }
                case VEC_GET_F64 -> {
                    int r = st.stack.get(st.stack.size() - 2).vtype().region();
                    int vecParam = (srcStack != null && srcStack.length >= 2) ? srcStack[srcStack.length - 2] : -1;
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                            cb.varOp(OP_LLOAD, vecLenSlot[vecParam]);
                            cb.invokestatic(RT_INTERNAL, "vecGetF64Len", "(JJ" + SEG_DESC + "J)D");
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecGetF64Seg", "(JJ" + SEG_DESC + ")D");
                        }
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecGetF64", "(JJ" + RT_DESC + ")D");
                    }
                }
                case VEC_SET_F64 -> {
                    int r = st.stack.get(st.stack.size() - 3).vtype().region();
                    int vecParam = (srcStack != null && srcStack.length >= 3) ? srcStack[srcStack.length - 3] : -1;
                    if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                            cb.varOp(OP_LLOAD, vecLenSlot[vecParam]);
                            cb.invokestatic(RT_INTERNAL, "vecSetF64Len", "(JJD" + SEG_DESC + "J)V");
                        } else {
                            cb.invokestatic(RT_INTERNAL, "vecSetF64Seg", "(JJD" + SEG_DESC + ")V");
                        }
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecSetF64", "(JJD" + RT_DESC + ")V");
                    }
                }
                case VEC_GET_ELEM_REF -> {
                    int sz = module.structs.get((int) ins.arg0).byteSize;
                    int r = st.stack.get(st.stack.size() - 2).vtype().region();
                    int vecParam = (srcStack != null && srcStack.length >= 2) ? srcStack[srcStack.length - 2] : -1;
                    cb.pushInt(sz);
                    if (vecParam >= 0 && vecLenSlot[vecParam] >= 0) {
                        cb.varOp(OP_LLOAD, vecLenSlot[vecParam]);
                        cb.invokestatic(RT_INTERNAL, "vecGetElemRefLen", "(JJIJ)J");
                    } else if (r >= 0 && r < fn.numRegions && segSlot[r] >= 0) {
                        cb.varOp(OP_ALOAD, segSlot[r]);
                        cb.invokestatic(RT_INTERNAL, "vecGetElemRefSeg", "(JJI" + SEG_DESC + ")J");
                    } else {
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(RT_INTERNAL, "vecGetElemRef", "(JJI" + RT_DESC + ")J");
                    }
                }
                case PUSH_STR_LIT -> {
                    cb.getstatic(className, "_gvm$strings", "[J");
                    cb.pushInt((int) ins.arg0);
                    cb.u1(OP_LALOAD);
                }
                case STR_CONCAT -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "strConcat", "(JJI" + RT_DESC + ")J");
                    reloadSegIfHoisted(cb, fn, r, nParams, rtSlot, segSlot);
                }
                case STR_LEN -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "strLen", "(J" + RT_DESC + ")J"); }
                case STR_EQ -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "strEq", "(JJ" + RT_DESC + ")J"); }
                case MAP_NEW -> {
                    int r = (int) ins.arg0;
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.pushInt(ins.arg1);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "mapNew", "(II" + RT_DESC + ")J");
                    reloadSegIfHoisted(cb, fn, r, nParams, rtSlot, segSlot);
                }
                case MAP_SET -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "mapSet", "(JJJ" + RT_DESC + ")V"); }
                case MAP_GET -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "mapGet", "(JJ" + RT_DESC + ")J"); }
                case MAP_LEN -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "mapLen", "(J" + RT_DESC + ")J"); }
                case MAP_DELETE -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "mapDelete", "(JJ" + RT_DESC + ")V"); }
                case UNION_PACK -> {
                    int r = (int) ins.arg0;
                    int uidx = ins.arg1 >> 8;
                    int tag = ins.arg1 & 0xFF;
                    UnionDef ud = module.unions.get(uidx);
                    int srcSz = module.structs.get(ud.implStructs.get(tag)).byteSize;
                    cb.varOp(OP_ILOAD, 2 * nParams + r);
                    cb.pushInt(ud.byteSize);
                    cb.pushInt(tag);
                    cb.pushInt(srcSz);
                    cb.varOp(OP_ALOAD, rtSlot);
                    cb.invokestatic(RT_INTERNAL, "unionPack", "(JIIII" + RT_DESC + ")J");
                    reloadSegIfHoisted(cb, fn, r, nParams, rtSlot, segSlot);
                }
                case UNION_TAG -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "unionTag", "(J" + RT_DESC + ")J"); }
                case UNION_UNPACK -> { cb.pushLong(8L); cb.u1(OP_LADD); }
                case INVOKE -> {
                    int calleeIdx = (int) ins.arg0;
                    if (emitSelfRecFast && calleeIdx == fnIdx) {
                        for (int r : accessedRegionList) cb.varOp(OP_ALOAD, segSlot[r]);
                        for (int p : hoistedVecParamList) cb.varOp(OP_LLOAD, vecLenSlot[p]);
                        cb.invokestatic(className, fastName, fastDesc);
                    } else {
                        FunctionDef callee = module.functions.get(calleeIdx);
                        for (int cr : ins.regionMap) cb.varOp(OP_ILOAD, 2 * nParams + cr);
                        cb.varOp(OP_ALOAD, rtSlot);
                        cb.invokestatic(className, "_gvm$" + callee.name, internalFnDesc(callee));
                        if (fnAllocates[calleeIdx]) {
                            Set<Integer> reloaded = new HashSet<>();
                            for (int cr : ins.regionMap) {
                                if (reloaded.add(cr)) reloadSegIfHoisted(cb, fn, cr, nParams, rtSlot, segSlot);
                            }
                        }
                    }
                }
                case RET -> cb.u1(fn.returnTypes.get(0).kind() == TypeKind.F64 ? OP_DRETURN : OP_LRETURN);
                case RET_VOID -> cb.u1(OP_RETURN);
                case PRINT_I64 -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "printI64", "(J" + RT_DESC + ")V"); }
                case PRINT_F64 -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "printF64", "(D" + RT_DESC + ")V"); }
                case PRINT_BOOL -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "printBool", "(J" + RT_DESC + ")V"); }
                case PRINT_STR -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "printStr", "(J" + RT_DESC + ")V"); }
                case PRINT_VEC_I64 -> { cb.varOp(OP_ALOAD, rtSlot); cb.invokestatic(RT_INTERNAL, "printVecI64", "(J" + RT_DESC + ")V"); }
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
            methods.add(new MethodRec(ACC_PUBLIC | ACC_STATIC, "_gvm$" + fn.name, internalFnDesc(fn), cb.toBytes(), maxJvmStack, totalLocals));
        }
    }

    // Only arena regions (fn.arenaRegion) can grow & relocate their backing MemorySegment.
    // Scratch stacks S0..S31 have fixed virtual segments, so segSlot[r] stays loop-invariant!
    private void reloadSegIfHoisted(CodeBuf cb, FunctionDef fn, int r, int nParams, int rtSlot, int[] segSlot) {
        if (r >= 0 && r == fn.arenaRegion && r < segSlot.length && segSlot[r] >= 0) {
            cb.varOp(OP_ALOAD, rtSlot);
            cb.getfield(RT_INTERNAL, "stacks", "[" + SEG_DESC);
            cb.varOp(OP_ILOAD, 2 * nParams + r);
            cb.u1(OP_AALOAD);
            cb.varOp(OP_ASTORE, segSlot[r]);
        }
    }

    private void maybeEmitPublicBridge(FunctionDef fn) {
        if (fn.name.equals("main")) {
            CodeBuf cb = new CodeBuf(cp);
            cb.invokestatic(RT_INTERNAL, "current", "()" + RT_DESC);
            cb.varOp(OP_ASTORE, 1);
            for (int r = 0; r < fn.numRegions; r++) cb.pushInt(r);
            cb.varOp(OP_ALOAD, 1);
            cb.invokestatic(className, "_gvm$main", internalFnDesc(fn));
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
            emitArenaPublicBridge(fn, javaName);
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
            else if (pd.equals("J")) cb.varOp(OP_LLOAD, inSlots[i]);
            else if (pd.equals("D")) cb.varOp(OP_DLOAD, inSlots[i]);
            else if (pd.equals("Z")) { cb.varOp(OP_ILOAD, inSlots[i]); cb.u1(OP_I2L); }
        }
        for (int r = 0; r < fn.numRegions; r++) cb.pushInt(r);
        cb.varOp(OP_ALOAD, rtSlot);
        cb.invokestatic(className, "_gvm$" + fn.name, internalFnDesc(fn));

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
                nextSlot += 2;
                cb.varOp(retVt.kind() == TypeKind.F64 ? OP_DSTORE : OP_LSTORE, retLocal);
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

    private void emitArenaPublicBridge(FunctionDef fn, String javaName) {
        ValueType retVt = fn.returnTypes.isEmpty() ? ValueType.voidType() : fn.returnTypes.get(0);
        String retDesc = switch (retVt.kind()) {
            case VOID -> "V";
            case F64 -> "D";
            case BOOL -> "Z";
            default -> "J"; // I64 or off-heap arena handle (ref)
        };

        List<String> paramDescs = new ArrayList<>();
        paramDescs.add(ARENA_DESC);
        for (ValueType pt : fn.paramTypes) {
            String pd = switch (pt.kind()) {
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
        cb.invokestatic(className, "_gvm$" + fn.name, internalFnDesc(fn));

        if (retVt.kind() == TypeKind.F64) {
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
        // (skips isAutoManaged check, validateRef, and try/finally leave — 100% C2-inlined!)
        CodeBuf fb = new CodeBuf(cp);
        int fRtSlot = nextSlot; // reuse free local slot
        fb.varOp(OP_ALOAD, 0);
        fb.invokevirtual(ARENA_INTERNAL, "pooledRuntime", "()" + RT_DESC);
        fb.varOp(OP_ASTORE, fRtSlot);
        for (int i = 0; i < fn.paramTypes.size(); i++) {
            ValueType pt = fn.paramTypes.get(i);
            int slot = inSlots[i + 1];
            if (pt.kind() == TypeKind.F64) fb.varOp(OP_DLOAD, slot);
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
        fb.varOp(OP_ALOAD, fRtSlot);
        fb.invokestatic(className, "_gvm$" + fn.name, internalFnDesc(fn));
        if (retVt.kind() == TypeKind.VOID) {
            fb.u1(OP_RETURN);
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
                fRtSlot + 2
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
            else if (pd.equals("Z")) cb.varOp(OP_ILOAD, inSlots[i]);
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
            case F64 -> "D";
            case BOOL -> "Z";
            default -> "J";
        };
        List<String> extraParams = new ArrayList<>();
        for (int i = 1; i < fn.paramTypes.size(); i++) {
            extraParams.add(switch (fn.paramTypes.get(i).kind()) {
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
            else if (pd.equals("Z")) cb.varOp(OP_ILOAD, inSlots[i]);
            else cb.varOp(OP_LLOAD, inSlots[i]);
        }
        cb.invokestatic(className, javaName, staticArenaDesc);

        if (retDesc.equals("V")) cb.u1(OP_RETURN);
        else if (retDesc.equals("D")) cb.u1(OP_DRETURN);
        else if (retDesc.equals("Z")) cb.u1(OP_IRETURN);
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
}
