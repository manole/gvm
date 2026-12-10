package gvm.compiler;

import gvm.compiler.Bytecode.*;
import gvm.compiler.Bytecode.Module;

import java.util.*;

/**
 * Load-time GVM v0.2 bytecode verifier enforcing Goose-model region & lifetime safety:
 * - Structured MARK / RESET nesting & post-RESET local/stack invalidation
 * - No dangling return references (mark_depth == 0 required on return)
 * - Outlives rule on SET_FIELD
 * - Stack-tip exclusivity for open vectors
 * - Call-site region aliasing checks across INVOKE
 */
public final class Verifier {
    public record AbstractVal(ValueType vtype, int markDepth) {}

    public record OpenVec(TypeKind elemKind, int structIdx) {}

    public static final class FrameState {
        public final List<AbstractVal> stack;
        public final List<AbstractVal> locals; // nullable entries
        public final int[] markDepths;
        public final OpenVec[] openVecs;

        public FrameState(List<AbstractVal> stack, List<AbstractVal> locals, int[] markDepths, OpenVec[] openVecs) {
            this.stack = stack;
            this.locals = locals;
            this.markDepths = markDepths;
            this.openVecs = openVecs;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof FrameState other)) return false;
            return stack.equals(other.stack)
                    && locals.equals(other.locals)
                    && Arrays.equals(markDepths, other.markDepths)
                    && Arrays.equals(openVecs, other.openVecs);
        }

        @Override
        public int hashCode() {
            return Objects.hash(stack, locals, Arrays.hashCode(markDepths), Arrays.hashCode(openVecs));
        }
    }

    private record Transition(int targetPc, FrameState state) {}

    public static void verifyModule(Module module) {
        if (module.functions.isEmpty()) {
            throw new VerificationException("Module has no functions");
        }
        if (module.entryFunc < 0 || module.entryFunc >= module.functions.size()) {
            throw new VerificationException("Invalid entry function index " + module.entryFunc);
        }
        for (FunctionDef fn : module.functions) {
            analyzeFunction(module, fn);
        }
    }

    public static Map<Integer, FrameState> analyzeFunction(Module module, FunctionDef fn) {
        if (fn.code.isEmpty()) {
            throw new VerificationException(fn.name + ": empty function body");
        }
        if (fn.localTypes.size() < fn.paramTypes.size()) {
            throw new VerificationException(fn.name + ": fewer local slots than parameters");
        }

        List<AbstractVal> initLocals = new ArrayList<>(Collections.nCopies(fn.localTypes.size(), null));
        for (int i = 0; i < fn.paramTypes.size(); i++) {
            ValueType pt = fn.paramTypes.get(i);
            if (pt.isRef() && pt.region() >= 0) {
                checkRegion(fn, pt.region(), 0);
            }
            initLocals.set(i, new AbstractVal(pt, 0));
        }

        FrameState start = new FrameState(
                List.of(),
                initLocals,
                new int[fn.numRegions],
                new OpenVec[fn.numRegions]
        );

        Map<Integer, FrameState> states = new HashMap<>();
        ArrayDeque<Integer> worklist = new ArrayDeque<>();
        states.put(0, start);
        worklist.add(0);

        while (!worklist.isEmpty()) {
            int pc = worklist.removeFirst();
            FrameState st = states.get(pc);
            Instruction ins = fn.code.get(pc);
            List<Transition> nexts = step(module, fn, pc, ins, st);
            for (Transition tr : nexts) {
                if (tr.targetPc < 0 || tr.targetPc >= fn.code.size()) {
                    throw new VerificationException(fn.name + "@" + pc + ": jump target " + tr.targetPc + " out of bounds");
                }
                FrameState prev = states.get(tr.targetPc);
                if (prev == null) {
                    states.put(tr.targetPc, tr.state);
                    worklist.add(tr.targetPc);
                } else {
                    FrameState merged = mergeStates(fn.name, tr.targetPc, prev, tr.state);
                    if (merged != null) {
                        states.put(tr.targetPc, merged);
                        worklist.add(tr.targetPc);
                    }
                }
            }
        }
        return states;
    }

    private static void checkRegion(FunctionDef fn, int r, int pc) {
        if (r < 0 || r >= fn.numRegions) {
            throw new VerificationException(fn.name + "@" + pc + ": region r" + r + " out of bounds");
        }
    }

    private static boolean typesCompatible(ValueType actual, ValueType expected) {
        if (actual.equals(expected)) return true;
        if (actual.isRefStr() && expected.isRefStr()) {
            return actual.region() == -1 || expected.region() == -1 || actual.region() == expected.region();
        }
        if (actual.isRef() && expected.isRef()) {
            return actual.structIdx() == expected.structIdx()
                    && actual.elemKind() == expected.elemKind()
                    && (expected.region() == -1 || actual.region() == expected.region());
        }
        return false;
    }

    private static ValueType mergeVType(ValueType a, ValueType b) {
        if (a.equals(b)) return a;
        if (a.isRefStr() && b.isRefStr()) {
            if (a.region() == -1) return b;
            if (b.region() == -1) return a;
        }
        return null;
    }

    private static FrameState mergeStates(String fnName, int pc, FrameState a, FrameState b) {
        if (!Arrays.equals(a.markDepths, b.markDepths)) {
            throw new VerificationException(fnName + "@" + pc + ": mismatched MARK depths at join");
        }
        if (!Arrays.equals(a.openVecs, b.openVecs)) {
            throw new VerificationException(fnName + "@" + pc + ": mismatched open VEC states at join");
        }
        if (a.stack.size() != b.stack.size()) {
            throw new VerificationException(fnName + "@" + pc + ": mismatched stack heights at join");
        }

        List<AbstractVal> newStack = new ArrayList<>(a.stack.size());
        for (int i = 0; i < a.stack.size(); i++) {
            AbstractVal va = a.stack.get(i);
            AbstractVal vb = b.stack.get(i);
            ValueType mt = mergeVType(va.vtype(), vb.vtype());
            if (mt == null) {
                throw new VerificationException(fnName + "@" + pc + ": mismatched stack types at join");
            }
            newStack.add(new AbstractVal(mt, Math.max(va.markDepth(), vb.markDepth())));
        }

        List<AbstractVal> newLocals = new ArrayList<>(a.locals.size());
        for (int i = 0; i < a.locals.size(); i++) {
            AbstractVal la = a.locals.get(i);
            AbstractVal lb = b.locals.get(i);
            if (la == null || lb == null) {
                newLocals.add(null);
            } else {
                ValueType mt = mergeVType(la.vtype(), lb.vtype());
                newLocals.add(mt == null ? null : new AbstractVal(mt, Math.max(la.markDepth(), lb.markDepth())));
            }
        }

        FrameState merged = new FrameState(newStack, newLocals, a.markDepths.clone(), a.openVecs.clone());
        return merged.equals(a) ? null : merged;
    }

    private static AbstractVal pop(List<AbstractVal> stack, String fnName, int pc) {
        if (stack.isEmpty()) {
            throw new VerificationException(fnName + "@" + pc + ": operand stack underflow");
        }
        return stack.remove(stack.size() - 1);
    }

    private static void expect(AbstractVal v, TypeKind k, String fnName, int pc) {
        if (v.vtype().kind() != k) {
            throw new VerificationException(fnName + "@" + pc + ": expected " + k + ", got " + v.vtype());
        }
    }

    private static final EnumSet<Op> ALLOC_OPS = EnumSet.of(
            Op.MARK, Op.RESET, Op.ALLOC_STRUCT, Op.VEC_OPEN_I64, Op.VEC_OPEN_F64,
            Op.VEC_OPEN_STRUCT, Op.VEC_RESUME_I64, Op.VEC_RESUME_F64, Op.VEC_RESUME_STRUCT,
            Op.STR_CONCAT, Op.MAP_NEW, Op.UNION_PACK
    );

    private static List<Transition> step(Module module, FunctionDef fn, int pc, Instruction ins, FrameState st) {
        List<AbstractVal> stack = new ArrayList<>(st.stack);
        List<AbstractVal> locs = new ArrayList<>(st.locals);
        int[] marks = st.markDepths.clone();
        OpenVec[] vecs = st.openVecs.clone();
        Op op = ins.op;

        switch (op) {
            case PUSH_I32 -> stack.add(new AbstractVal(ValueType.i32(), 0));
            case PUSH_I64 -> stack.add(new AbstractVal(ValueType.i64(), 0));
            case PUSH_F64 -> stack.add(new AbstractVal(ValueType.f64(), 0));
            case PUSH_BOOL -> stack.add(new AbstractVal(ValueType.boolType(), 0));
            case POP -> pop(stack, fn.name, pc);
            case DUP -> {
                AbstractVal v = pop(stack, fn.name, pc);
                stack.add(v);
                stack.add(v);
            }
            case LOAD_LOCAL -> {
                int idx = (int) ins.arg0;
                if (idx < 0 || idx >= locs.size()) {
                    throw new VerificationException(fn.name + "@" + pc + ": invalid local index " + idx);
                }
                AbstractVal v = locs.get(idx);
                if (v == null) {
                    throw new VerificationException(fn.name + "@" + pc + ": load of uninitialized or post-RESET local " + idx);
                }
                stack.add(v);
            }
            case STORE_LOCAL -> {
                int idx = (int) ins.arg0;
                if (idx < 0 || idx >= locs.size()) {
                    throw new VerificationException(fn.name + "@" + pc + ": invalid local index " + idx);
                }
                AbstractVal v = pop(stack, fn.name, pc);
                if (!typesCompatible(v.vtype(), fn.localTypes.get(idx))) {
                    throw new VerificationException(fn.name + "@" + pc + ": local " + idx + " type mismatch");
                }
                locs.set(idx, v);
            }
            case I32_ADD, I32_SUB, I32_MUL, I32_DIV, I32_MOD, I32_BAND, I32_BOR, I32_BXOR, I32_SHL, I32_SHR, I32_USHR -> {
                expect(pop(stack, fn.name, pc), TypeKind.I32, fn.name, pc);
                expect(pop(stack, fn.name, pc), TypeKind.I32, fn.name, pc);
                stack.add(new AbstractVal(ValueType.i32(), 0));
            }
            case I32_NEG -> {
                expect(pop(stack, fn.name, pc), TypeKind.I32, fn.name, pc);
                stack.add(new AbstractVal(ValueType.i32(), 0));
            }
            case I32_EQ, I32_NEQ, I32_LT, I32_LE, I32_GT, I32_GE -> {
                expect(pop(stack, fn.name, pc), TypeKind.I32, fn.name, pc);
                expect(pop(stack, fn.name, pc), TypeKind.I32, fn.name, pc);
                stack.add(new AbstractVal(ValueType.boolType(), 0));
            }
            case I32_TO_I64 -> {
                expect(pop(stack, fn.name, pc), TypeKind.I32, fn.name, pc);
                stack.add(new AbstractVal(ValueType.i64(), 0));
            }
            case I64_TO_I32 -> {
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                stack.add(new AbstractVal(ValueType.i32(), 0));
            }
            case I32_TO_F64 -> {
                expect(pop(stack, fn.name, pc), TypeKind.I32, fn.name, pc);
                stack.add(new AbstractVal(ValueType.f64(), 0));
            }
            case F64_TO_I32 -> {
                expect(pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc);
                stack.add(new AbstractVal(ValueType.i32(), 0));
            }
            case ADD, SUB, MUL, DIV, MOD, BAND, BOR, BXOR, SHL, SHR, USHR -> {
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                stack.add(new AbstractVal(ValueType.i64(), 0));
            }
            case NEG -> {
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                stack.add(new AbstractVal(ValueType.i64(), 0));
            }
            case EQ, NEQ -> {
                AbstractVal b = pop(stack, fn.name, pc);
                AbstractVal a = pop(stack, fn.name, pc);
                if (a.vtype().kind() != b.vtype().kind()
                        || (a.vtype().kind() != TypeKind.I64 && a.vtype().kind() != TypeKind.BOOL)) {
                    throw new VerificationException(fn.name + "@" + pc + ": invalid EQ/NEQ operands");
                }
                stack.add(new AbstractVal(ValueType.boolType(), 0));
            }
            case LT, LE, GT, GE -> {
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                stack.add(new AbstractVal(ValueType.boolType(), 0));
            }
            case NOT -> {
                expect(pop(stack, fn.name, pc), TypeKind.BOOL, fn.name, pc);
                stack.add(new AbstractVal(ValueType.boolType(), 0));
            }
            case AND, OR -> {
                expect(pop(stack, fn.name, pc), TypeKind.BOOL, fn.name, pc);
                expect(pop(stack, fn.name, pc), TypeKind.BOOL, fn.name, pc);
                stack.add(new AbstractVal(ValueType.boolType(), 0));
            }
            case FADD, FSUB, FMUL, FDIV -> {
                expect(pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc);
                expect(pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc);
                stack.add(new AbstractVal(ValueType.f64(), 0));
            }
            case FNEG, FSQRT, FSIN, FCOS, FABS -> {
                expect(pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc);
                stack.add(new AbstractVal(ValueType.f64(), 0));
            }
            case FEQ, FNEQ, FLT, FLE, FGT, FGE -> {
                expect(pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc);
                expect(pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc);
                stack.add(new AbstractVal(ValueType.boolType(), 0));
            }
            case I64_TO_F64 -> {
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                stack.add(new AbstractVal(ValueType.f64(), 0));
            }
            case F64_TO_I64 -> {
                expect(pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc);
                stack.add(new AbstractVal(ValueType.i64(), 0));
            }
            case JMP -> {
                return List.of(new Transition((int) ins.arg0, new FrameState(stack, locs, marks, vecs)));
            }
            case JMP_IF_FALSE -> {
                expect(pop(stack, fn.name, pc), TypeKind.BOOL, fn.name, pc);
                FrameState s = new FrameState(stack, locs, marks, vecs);
                return List.of(new Transition(pc + 1, s), new Transition((int) ins.arg0, s));
            }
            case MARK -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (vecs[r] != null) {
                    throw new VerificationException(fn.name + "@" + pc + ": cannot MARK r" + r + " while vec is open");
                }
                marks[r]++;
            }
            case RESET -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (marks[r] <= 0) {
                    throw new VerificationException(fn.name + "@" + pc + ": RESET r" + r + " without MARK");
                }
                if (vecs[r] != null) {
                    throw new VerificationException(fn.name + "@" + pc + ": cannot RESET r" + r + " while vec is open");
                }
                marks[r]--;
                int newDepth = marks[r];
                for (AbstractVal sv : stack) {
                    if (sv.vtype().isRef() && sv.vtype().region() == r && sv.markDepth() > newDepth) {
                        throw new VerificationException(fn.name + "@" + pc + ": RESET r" + r + " invalidates live reference on operand stack");
                    }
                }
                for (int i = 0; i < locs.size(); i++) {
                    AbstractVal lv = locs.get(i);
                    if (lv != null && lv.vtype().isRef() && lv.vtype().region() == r && lv.markDepth() > newDepth) {
                        locs.set(i, null);
                    }
                }
            }
            case ALLOC_STRUCT -> {
                int r = (int) ins.arg0;
                int sidx = ins.arg1;
                checkRegion(fn, r, pc);
                if (sidx < 0 || sidx >= module.structs.size()) {
                    throw new VerificationException(fn.name + "@" + pc + ": invalid struct index " + sidx);
                }
                if (vecs[r] != null) {
                    throw new VerificationException(fn.name + "@" + pc + ": cannot ALLOC_STRUCT on r" + r + " while vec is open");
                }
                stack.add(new AbstractVal(ValueType.refStruct(r, sidx), marks[r]));
            }
            case GET_FIELD -> {
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRefStruct()) {
                    throw new VerificationException(fn.name + "@" + pc + ": GET_FIELD requires struct ref");
                }
                StructDef sd = module.structs.get(ref.vtype().structIdx());
                ValueType ft = sd.fields.get((int) ins.arg0).vtype;
                if (ft.kind() == TypeKind.STRUCT) {
                    throw new VerificationException(fn.name + "@" + pc + ": use GET_SUBSTRUCT_REF for nested struct");
                }
                stack.add(new AbstractVal(ft, ft.isRef() ? ref.markDepth() : 0));
            }
            case SET_FIELD -> {
                AbstractVal val = pop(stack, fn.name, pc);
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRefStruct()) {
                    throw new VerificationException(fn.name + "@" + pc + ": SET_FIELD requires struct ref");
                }
                StructDef sd = module.structs.get(ref.vtype().structIdx());
                ValueType ft = sd.fields.get((int) ins.arg0).vtype;
                if (!typesCompatible(val.vtype(), ft)) {
                    throw new VerificationException(fn.name + "@" + pc + ": SET_FIELD type mismatch");
                }
                if (val.vtype().isRef() && val.vtype().region() >= 0 && val.markDepth() > ref.markDepth()) {
                    throw new VerificationException(fn.name + "@" + pc + ": lifetime outlives violation on SET_FIELD");
                }
            }
            case GET_SUBSTRUCT_REF -> {
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRefStruct()) {
                    throw new VerificationException(fn.name + "@" + pc + ": GET_SUBSTRUCT_REF requires struct ref");
                }
                StructDef sd = module.structs.get(ref.vtype().structIdx());
                ValueType ft = sd.fields.get((int) ins.arg0).vtype;
                if (ft.kind() != TypeKind.STRUCT) {
                    throw new VerificationException(fn.name + "@" + pc + ": field is not a nested inline struct");
                }
                stack.add(new AbstractVal(ValueType.refStruct(ref.vtype().region(), ft.structIdx()), ref.markDepth()));
            }
            case COPY_STRUCT -> {
                int sidx = (int) ins.arg0;
                AbstractVal src = pop(stack, fn.name, pc);
                AbstractVal dst = pop(stack, fn.name, pc);
                if (!src.vtype().isRefStruct() || src.vtype().structIdx() != sidx
                        || !dst.vtype().isRefStruct() || dst.vtype().structIdx() != sidx) {
                    throw new VerificationException(fn.name + "@" + pc + ": COPY_STRUCT mismatch");
                }
            }
            case VEC_OPEN_I64 -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (vecs[r] != null) throw new VerificationException(fn.name + "@" + pc + ": vec already open on r" + r);
                vecs[r] = new OpenVec(TypeKind.I64, -1);
                stack.add(new AbstractVal(ValueType.refVecI64(r), marks[r]));
            }
            case VEC_OPEN_F64 -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (vecs[r] != null) throw new VerificationException(fn.name + "@" + pc + ": vec already open on r" + r);
                vecs[r] = new OpenVec(TypeKind.F64, -1);
                stack.add(new AbstractVal(ValueType.refVecF64(r), marks[r]));
            }
            case VEC_OPEN_STRUCT -> {
                int r = (int) ins.arg0;
                int sidx = ins.arg1;
                checkRegion(fn, r, pc);
                if (vecs[r] != null) throw new VerificationException(fn.name + "@" + pc + ": vec already open on r" + r);
                vecs[r] = new OpenVec(TypeKind.STRUCT, sidx);
                stack.add(new AbstractVal(ValueType.refVecStruct(r, sidx), marks[r]));
            }
            case VEC_RESUME_I64 -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (vecs[r] != null) throw new VerificationException(fn.name + "@" + pc + ": vec already open on r" + r);
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRef() || ref.vtype().elemKind() != TypeKind.I64 || ref.vtype().region() != r) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_RESUME_I64 requires ref<r" + r + ", vec<i64>>");
                }
                vecs[r] = new OpenVec(TypeKind.I64, -1);
            }
            case VEC_RESUME_F64 -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (vecs[r] != null) throw new VerificationException(fn.name + "@" + pc + ": vec already open on r" + r);
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRef() || ref.vtype().elemKind() != TypeKind.F64 || ref.vtype().region() != r) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_RESUME_F64 requires ref<r" + r + ", vec<f64>>");
                }
                vecs[r] = new OpenVec(TypeKind.F64, -1);
            }
            case VEC_RESUME_STRUCT -> {
                int r = (int) ins.arg0;
                int sidx = ins.arg1;
                checkRegion(fn, r, pc);
                if (vecs[r] != null) throw new VerificationException(fn.name + "@" + pc + ": vec already open on r" + r);
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRef() || ref.vtype().elemKind() != TypeKind.VEC || ref.vtype().structIdx() != sidx || ref.vtype().region() != r) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_RESUME_STRUCT requires ref<r" + r + ", vec<struct#" + sidx + ">>");
                }
                vecs[r] = new OpenVec(TypeKind.STRUCT, sidx);
            }
            case VEC_PUSH_I64 -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (!new OpenVec(TypeKind.I64, -1).equals(vecs[r])) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_PUSH_I64 without open vec<i64>");
                }
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
            }
            case VEC_PUSH_F64 -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (!new OpenVec(TypeKind.F64, -1).equals(vecs[r])) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_PUSH_F64 without open vec<f64>");
                }
                expect(pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc);
            }
            case VEC_PUSH_STRUCT -> {
                int r = (int) ins.arg0;
                int sidx = ins.arg1;
                checkRegion(fn, r, pc);
                if (!new OpenVec(TypeKind.STRUCT, sidx).equals(vecs[r])) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_PUSH_STRUCT without matching open vec");
                }
                AbstractVal v = pop(stack, fn.name, pc);
                if (!v.vtype().isRefStruct() || v.vtype().structIdx() != sidx) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_PUSH_STRUCT element mismatch");
                }
            }
            case VEC_EMPLACE_STRUCT -> {
                int r = (int) ins.arg0;
                int sidx = ins.arg1;
                checkRegion(fn, r, pc);
                if (!new OpenVec(TypeKind.STRUCT, sidx).equals(vecs[r])) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_EMPLACE_STRUCT without matching open vec");
                }
                stack.add(new AbstractVal(ValueType.refStruct(r, sidx), marks[r]));
            }
            case VEC_CLOSE -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (vecs[r] == null) throw new VerificationException(fn.name + "@" + pc + ": VEC_CLOSE with no open vec");
                vecs[r] = null;
            }
            case VEC_LEN -> {
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRefVec()) throw new VerificationException(fn.name + "@" + pc + ": VEC_LEN requires vec ref");
                stack.add(new AbstractVal(ValueType.i64(), 0));
            }
            case VEC_GET_I64 -> {
                AbstractVal idx = pop(stack, fn.name, pc);
                if (idx.vtype().kind() != TypeKind.I64 && idx.vtype().kind() != TypeKind.I32) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_GET_I64 index must be i32 or i64");
                }
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRef() || ref.vtype().elemKind() != TypeKind.I64) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_GET_I64 requires vec<i64>");
                }
                stack.add(new AbstractVal(ValueType.i64(), 0));
            }
            case VEC_SET_I64 -> {
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                AbstractVal idx = pop(stack, fn.name, pc);
                if (idx.vtype().kind() != TypeKind.I64 && idx.vtype().kind() != TypeKind.I32) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_SET_I64 index must be i32 or i64");
                }
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRef() || ref.vtype().elemKind() != TypeKind.I64) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_SET_I64 requires vec<i64>");
                }
            }
            case VEC_GET_F64 -> {
                AbstractVal idx = pop(stack, fn.name, pc);
                if (idx.vtype().kind() != TypeKind.I64 && idx.vtype().kind() != TypeKind.I32) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_GET_F64 index must be i32 or i64");
                }
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRef() || ref.vtype().elemKind() != TypeKind.F64) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_GET_F64 requires vec<f64>");
                }
                stack.add(new AbstractVal(ValueType.f64(), 0));
            }
            case VEC_SET_F64 -> {
                expect(pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc);
                AbstractVal idx = pop(stack, fn.name, pc);
                if (idx.vtype().kind() != TypeKind.I64 && idx.vtype().kind() != TypeKind.I32) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_SET_F64 index must be i32 or i64");
                }
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRef() || ref.vtype().elemKind() != TypeKind.F64) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_SET_F64 requires vec<f64>");
                }
            }
            case VEC_GET_ELEM_REF -> {
                int sidx = (int) ins.arg0;
                AbstractVal idx = pop(stack, fn.name, pc);
                if (idx.vtype().kind() != TypeKind.I64 && idx.vtype().kind() != TypeKind.I32) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_GET_ELEM_REF index must be i32 or i64");
                }
                AbstractVal ref = pop(stack, fn.name, pc);
                if (!ref.vtype().isRef() || ref.vtype().elemKind() != TypeKind.VEC || ref.vtype().structIdx() != sidx) {
                    throw new VerificationException(fn.name + "@" + pc + ": VEC_GET_ELEM_REF requires vec<struct>");
                }
                stack.add(new AbstractVal(ValueType.refStruct(ref.vtype().region(), sidx), ref.markDepth()));
            }
            case PUSH_STR_LIT -> {
                if (ins.arg0 < 0 || ins.arg0 >= module.stringPool.size()) {
                    throw new VerificationException(fn.name + "@" + pc + ": invalid string pool index");
                }
                stack.add(new AbstractVal(ValueType.refStr(-1), 0));
            }
            case STR_CONCAT -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (vecs[r] != null) throw new VerificationException(fn.name + "@" + pc + ": cannot STR_CONCAT while vec is open");
                AbstractVal b = pop(stack, fn.name, pc);
                AbstractVal a = pop(stack, fn.name, pc);
                if (!a.vtype().isRefStr() || !b.vtype().isRefStr()) {
                    throw new VerificationException(fn.name + "@" + pc + ": STR_CONCAT requires two str refs");
                }
                stack.add(new AbstractVal(ValueType.refStr(r), marks[r]));
            }
            case STR_LEN -> {
                if (!pop(stack, fn.name, pc).vtype().isRefStr()) {
                    throw new VerificationException(fn.name + "@" + pc + ": STR_LEN requires str ref");
                }
                stack.add(new AbstractVal(ValueType.i64(), 0));
            }
            case STR_EQ -> {
                AbstractVal b = pop(stack, fn.name, pc);
                AbstractVal a = pop(stack, fn.name, pc);
                if (!a.vtype().isRefStr() || !b.vtype().isRefStr()) {
                    throw new VerificationException(fn.name + "@" + pc + ": STR_EQ requires two str refs");
                }
                stack.add(new AbstractVal(ValueType.boolType(), 0));
            }
            case MAP_NEW -> {
                int r = (int) ins.arg0;
                checkRegion(fn, r, pc);
                if (vecs[r] != null) throw new VerificationException(fn.name + "@" + pc + ": cannot MAP_NEW while vec is open");
                stack.add(new AbstractVal(ValueType.refMapI64(r), marks[r]));
            }
            case MAP_SET -> {
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                if (!pop(stack, fn.name, pc).vtype().isRefMap()) {
                    throw new VerificationException(fn.name + "@" + pc + ": MAP_SET requires map ref");
                }
            }
            case MAP_GET -> {
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                if (!pop(stack, fn.name, pc).vtype().isRefMap()) {
                    throw new VerificationException(fn.name + "@" + pc + ": MAP_GET requires map ref");
                }
                stack.add(new AbstractVal(ValueType.i64(), 0));
            }
            case MAP_LEN -> {
                if (!pop(stack, fn.name, pc).vtype().isRefMap()) {
                    throw new VerificationException(fn.name + "@" + pc + ": MAP_LEN requires map ref");
                }
                stack.add(new AbstractVal(ValueType.i64(), 0));
            }
            case MAP_DELETE -> {
                expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
                if (!pop(stack, fn.name, pc).vtype().isRefMap()) {
                    throw new VerificationException(fn.name + "@" + pc + ": MAP_DELETE requires map ref");
                }
            }
            case UNION_PACK -> {
                int r = (int) ins.arg0;
                int uidx = ins.arg1 >> 8;
                int tag = ins.arg1 & 0xFF;
                checkRegion(fn, r, pc);
                if (vecs[r] != null) throw new VerificationException(fn.name + "@" + pc + ": cannot UNION_PACK while vec is open");
                UnionDef ud = module.unions.get(uidx);
                int expectedSidx = ud.implStructs.get(tag);
                AbstractVal v = pop(stack, fn.name, pc);
                if (!v.vtype().isRefStruct() || v.vtype().structIdx() != expectedSidx) {
                    throw new VerificationException(fn.name + "@" + pc + ": UNION_PACK struct mismatch");
                }
                stack.add(new AbstractVal(ValueType.refUnion(r, uidx), marks[r]));
            }
            case UNION_TAG -> {
                if (!pop(stack, fn.name, pc).vtype().isRefUnion()) {
                    throw new VerificationException(fn.name + "@" + pc + ": UNION_TAG requires union ref");
                }
                stack.add(new AbstractVal(ValueType.i64(), 0));
            }
            case UNION_UNPACK -> {
                int sidx = (int) ins.arg0;
                AbstractVal u = pop(stack, fn.name, pc);
                if (!u.vtype().isRefUnion()) {
                    throw new VerificationException(fn.name + "@" + pc + ": UNION_UNPACK requires union ref");
                }
                stack.add(new AbstractVal(ValueType.refStruct(u.vtype().region(), sidx), u.markDepth()));
            }
            case INVOKE -> {
                FunctionDef callee = module.functions.get((int) ins.arg0);
                if (ins.regionMap.length != callee.numRegions) {
                    throw new VerificationException(fn.name + "@" + pc + ": INVOKE region map length mismatch");
                }
                Set<Integer> calleeMut = new HashSet<>();
                for (Instruction cins : callee.code) {
                    if (ALLOC_OPS.contains(cins.op)) {
                        calleeMut.add((int) cins.arg0);
                    }
                }
                for (int cr = 0; cr < ins.regionMap.length; cr++) {
                    int callerR = ins.regionMap[cr];
                    checkRegion(fn, callerR, pc);
                    if (vecs[callerR] != null && calleeMut.contains(cr)) {
                        throw new VerificationException(
                                fn.name + "@" + pc + ": cannot pass region r" + callerR + " with open vec to " + callee.name
                        );
                    }
                }
                List<AbstractVal> args = new ArrayList<>(callee.paramTypes.size());
                for (int i = 0; i < callee.paramTypes.size(); i++) {
                    args.add(pop(stack, fn.name, pc));
                }
                Collections.reverse(args);
                for (int i = 0; i < callee.paramTypes.size(); i++) {
                    ValueType expected = callee.paramTypes.get(i);
                    ValueType remapped = (expected.isRef() && expected.region() >= 0)
                            ? expected.withRegion(ins.regionMap[expected.region()])
                            : expected;
                    if (!typesCompatible(args.get(i).vtype(), remapped)) {
                        throw new VerificationException(fn.name + "@" + pc + ": INVOKE " + callee.name + " arg " + i + " mismatch");
                    }
                }
                for (ValueType rt : callee.returnTypes) {
                    if (rt.isRef() && rt.region() >= 0) {
                        int outR = ins.regionMap[rt.region()];
                        stack.add(new AbstractVal(rt.withRegion(outR), marks[outR]));
                    } else {
                        stack.add(new AbstractVal(rt, 0));
                    }
                }
            }
            case PRINT_I32 -> expect(pop(stack, fn.name, pc), TypeKind.I32, fn.name, pc);
            case PRINT_I64 -> expect(pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc);
            case PRINT_F64 -> expect(pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc);
            case PRINT_BOOL -> expect(pop(stack, fn.name, pc), TypeKind.BOOL, fn.name, pc);
            case PRINT_STR -> {
                if (!pop(stack, fn.name, pc).vtype().isRefStr()) {
                    throw new VerificationException(fn.name + "@" + pc + ": PRINT_STR requires str ref");
                }
            }
            case PRINT_VEC_I64 -> {
                AbstractVal v = pop(stack, fn.name, pc);
                if (!v.vtype().isRef() || v.vtype().elemKind() != TypeKind.I64) {
                    throw new VerificationException(fn.name + "@" + pc + ": PRINT_VEC_I64 requires vec<i64>");
                }
            }
            case RET -> {
                for (int m : marks) {
                    if (m != 0) throw new VerificationException(fn.name + "@" + pc + ": RET with unclosed MARKs");
                }
                for (OpenVec ov : vecs) {
                    if (ov != null) throw new VerificationException(fn.name + "@" + pc + ": RET with open VECs");
                }
                if (fn.returnTypes.isEmpty()) {
                    throw new VerificationException(fn.name + "@" + pc + ": RET in void function");
                }
                List<AbstractVal> vals = new ArrayList<>(fn.returnTypes.size());
                for (int i = 0; i < fn.returnTypes.size(); i++) {
                    vals.add(pop(stack, fn.name, pc));
                }
                Collections.reverse(vals);
                for (int i = 0; i < vals.size(); i++) {
                    AbstractVal val = vals.get(i);
                    if (!typesCompatible(val.vtype(), fn.returnTypes.get(i))) {
                        throw new VerificationException(fn.name + "@" + pc + ": RET type mismatch");
                    }
                    if (val.vtype().isRef() && val.vtype().region() >= 0 && val.markDepth() > 0) {
                        throw new VerificationException(fn.name + "@" + pc + ": dangling return reference from marked scope");
                    }
                }
                return List.of();
            }
            case RET_VOID -> {
                for (int m : marks) {
                    if (m != 0) throw new VerificationException(fn.name + "@" + pc + ": RET_VOID with unclosed MARKs");
                }
                for (OpenVec ov : vecs) {
                    if (ov != null) throw new VerificationException(fn.name + "@" + pc + ": RET_VOID with open VECs");
                }
                if (!fn.returnTypes.isEmpty()) {
                    throw new VerificationException(fn.name + "@" + pc + ": RET_VOID in non-void function");
                }
                return List.of();
            }
        }
        return List.of(new Transition(pc + 1, new FrameState(stack, locs, marks, vecs)));
    }
}
