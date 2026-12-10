package gvm.compiler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * GVM v0.2 intermediate representation: types, inline layouts, opcodes, functions, and modules.
 */
public final class Bytecode {
    public static final int NUM_DATA_STACKS = 32; // Dynamic scratch stack pool S0..S31 per thread
    public static final int STATIC_STACK_ID = 0xFE;
    public static final int SLOT_SIZE = 8;

    public enum TypeKind {
        VOID, I32, I64, F64, BOOL, STRUCT, VEC, STR, MAP, UNION, REF
    }

    public record ValueType(TypeKind kind, int structIdx, TypeKind elemKind, int region) {
        private static final ValueType VOID_TYPE = new ValueType(TypeKind.VOID, -1, null, -1);
        private static final ValueType I32_TYPE = new ValueType(TypeKind.I32, -1, null, -1);
        private static final ValueType I64_TYPE = new ValueType(TypeKind.I64, -1, null, -1);
        private static final ValueType F64_TYPE = new ValueType(TypeKind.F64, -1, null, -1);
        private static final ValueType BOOL_TYPE = new ValueType(TypeKind.BOOL, -1, null, -1);
        private static final ValueType STATIC_STR_TYPE = new ValueType(TypeKind.REF, -1, TypeKind.STR, -1);

        public static ValueType voidType() { return VOID_TYPE; }
        public static ValueType i32() { return I32_TYPE; }
        public static ValueType i64() { return I64_TYPE; }
        public static ValueType f64() { return F64_TYPE; }
        public static ValueType boolType() { return BOOL_TYPE; }
        public static ValueType structVal(int sidx) { return new ValueType(TypeKind.STRUCT, sidx, null, -1); }
        public static ValueType refStruct(int region, int sidx) { return new ValueType(TypeKind.REF, sidx, TypeKind.STRUCT, region); }
        public static ValueType refUnion(int region, int uidx) { return new ValueType(TypeKind.REF, uidx, TypeKind.UNION, region); }
        public static ValueType refVecI64(int region) { return new ValueType(TypeKind.REF, -1, TypeKind.I64, region); }
        public static ValueType refVecF64(int region) { return new ValueType(TypeKind.REF, -1, TypeKind.F64, region); }
        public static ValueType refVecStruct(int region, int sidx) { return new ValueType(TypeKind.REF, sidx, TypeKind.VEC, region); }
        public static ValueType refStr(int region) { return region == -1 ? STATIC_STR_TYPE : new ValueType(TypeKind.REF, -1, TypeKind.STR, region); }
        public static ValueType refMapI64(int region) { return new ValueType(TypeKind.REF, -1, TypeKind.MAP, region); }

        public boolean isRef() { return kind == TypeKind.REF; }
        public boolean isRefStruct() { return kind == TypeKind.REF && elemKind == TypeKind.STRUCT; }
        public boolean isRefUnion() { return kind == TypeKind.REF && elemKind == TypeKind.UNION; }
        public boolean isRefStr() { return kind == TypeKind.REF && elemKind == TypeKind.STR; }
        public boolean isRefMap() { return kind == TypeKind.REF && elemKind == TypeKind.MAP; }
        public boolean isRefVec() {
            return kind == TypeKind.REF && (
                    ((elemKind == TypeKind.I64 || elemKind == TypeKind.F64) && structIdx == -1)
                            || elemKind == TypeKind.VEC
            );
        }

        public ValueType withRegion(int newRegion) {
            return new ValueType(kind, structIdx, elemKind, newRegion);
        }
    }

    public static final class FieldDef {
        public final String name;
        public final ValueType vtype;
        public int offset;
        public int byteSize = SLOT_SIZE;

        public FieldDef(String name, ValueType vtype) {
            this.name = name;
            this.vtype = vtype;
        }
    }

    public static final class StructDef {
        public final String name;
        public final List<FieldDef> fields = new ArrayList<>();
        public int byteSize;
        private Map<String, Integer> fieldIndexMap;

        public StructDef(String name) {
            this.name = name;
        }

        public void computeLayout(List<StructDef> allStructs) {
            int off = 0;
            Map<String, Integer> idxMap = new HashMap<>(fields.size() * 2);
            for (int i = 0; i < fields.size(); i++) {
                FieldDef f = fields.get(i);
                idxMap.put(f.name, i);
                f.offset = off;
                if (f.vtype.kind() == TypeKind.STRUCT) {
                    StructDef child = allStructs.get(f.vtype.structIdx());
                    if (child.byteSize == 0) {
                        child.computeLayout(allStructs);
                    }
                    f.byteSize = child.byteSize;
                } else {
                    f.byteSize = SLOT_SIZE;
                }
                off += f.byteSize;
            }
            this.fieldIndexMap = idxMap;
            this.byteSize = Math.max(off, SLOT_SIZE);
        }

        public int fieldIndex(String fname) {
            if (fieldIndexMap != null) {
                Integer idx = fieldIndexMap.get(fname);
                if (idx != null) return idx;
            } else {
                for (int i = 0; i < fields.size(); i++) {
                    if (fields.get(i).name.equals(fname)) {
                        return i;
                    }
                }
            }
            throw new CompileException("Value class '" + name + "' has no field '" + fname + "'");
        }
    }

    public static final class UnionDef {
        public final String name;
        public final List<Integer> implStructs = new ArrayList<>();
        public int byteSize = SLOT_SIZE;

        public UnionDef(String name, List<Integer> impls) {
            this.name = name;
            this.implStructs.addAll(impls);
        }

        public void computeLayout(List<StructDef> allStructs) {
            int maxPayload = SLOT_SIZE;
            for (int si : implStructs) {
                maxPayload = Math.max(maxPayload, allStructs.get(si).byteSize);
            }
            this.byteSize = SLOT_SIZE + maxPayload;
        }
    }

    public enum Op {
        PUSH_I32, PUSH_I64, PUSH_F64, PUSH_BOOL, LOAD_LOCAL, STORE_LOCAL, POP, DUP,
        I32_ADD, I32_SUB, I32_MUL, I32_DIV, I32_MOD, I32_NEG,
        I32_BAND, I32_BOR, I32_BXOR, I32_SHL, I32_SHR, I32_USHR,
        I32_EQ, I32_NEQ, I32_LT, I32_LE, I32_GT, I32_GE,
        I32_TO_I64, I64_TO_I32, I32_TO_F64, F64_TO_I32,
        ADD, SUB, MUL, DIV, MOD, NEG, BAND, BOR, BXOR, SHL, SHR, USHR, EQ, NEQ, LT, LE, GT, GE, NOT, AND, OR,
        FADD, FSUB, FMUL, FDIV, FNEG, FSQRT, FSIN, FCOS, FABS, FEQ, FNEQ, FLT, FLE, FGT, FGE, I64_TO_F64, F64_TO_I64,
        JMP, JMP_IF_FALSE, INVOKE, RET, RET_VOID,
        MARK, RESET, ALLOC_STRUCT, ALLOC_STRUCT_RAW, GET_FIELD, SET_FIELD, GET_SUBSTRUCT_REF, COPY_STRUCT,
        VEC_OPEN_I64, VEC_OPEN_F64, VEC_OPEN_STRUCT,
        VEC_RESUME_I64, VEC_RESUME_F64, VEC_RESUME_STRUCT,
        VEC_PUSH_I64, VEC_PUSH_F64, VEC_PUSH_STRUCT, VEC_EMPLACE_STRUCT, VEC_CLOSE,
        VEC_LEN, VEC_GET_I64, VEC_SET_I64, VEC_GET_F64, VEC_SET_F64, VEC_GET_ELEM_REF,
        PUSH_STR_LIT, STR_CONCAT, STR_LEN, STR_EQ,
        MAP_NEW, MAP_SET, MAP_GET, MAP_LEN, MAP_DELETE,
        UNION_PACK, UNION_TAG, UNION_UNPACK,
        PRINT_I32, PRINT_I64, PRINT_F64, PRINT_BOOL, PRINT_STR, PRINT_VEC_I64
    }

    public static final class Instruction {
        private static final int[] EMPTY_REGIONS = new int[0];
        public final Op op;
        public long arg0;
        public int arg1;
        public final int[] regionMap;

        public Instruction(Op op, long arg0, int arg1, int[] regionMap) {
            this.op = op;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.regionMap = (regionMap == null || regionMap.length == 0) ? EMPTY_REGIONS : regionMap;
        }
    }

    public static final class FunctionDef {
        public final String name;
        public final int numRegions;
        public final int arenaRegion; // >= 0 if method accepts a first-class GvmArena parameter
        public final List<ValueType> paramTypes;
        public final List<ValueType> returnTypes;
        public final List<ValueType> localTypes;
        public final List<Instruction> code;

        public FunctionDef(
                String name,
                int numRegions,
                int arenaRegion,
                List<ValueType> paramTypes,
                List<ValueType> returnTypes,
                List<ValueType> localTypes,
                List<Instruction> code
        ) {
            this.name = name;
            this.numRegions = numRegions;
            this.arenaRegion = arenaRegion;
            this.paramTypes = paramTypes;
            this.returnTypes = returnTypes;
            this.localTypes = localTypes;
            this.code = code;
        }
    }

    public static final class Module {
        public final List<StructDef> structs;
        public final List<UnionDef> unions;
        public final List<String> stringPool;
        public final List<FunctionDef> functions;
        public final int entryFunc;

        public Module(
                List<StructDef> structs,
                List<UnionDef> unions,
                List<String> stringPool,
                List<FunctionDef> functions,
                int entryFunc
        ) {
            this.structs = structs;
            this.unions = unions;
            this.stringPool = stringPool;
            this.functions = functions;
            this.entryFunc = entryFunc;
        }
    }

    public static final class CompileException extends RuntimeException {
        public CompileException(String message) {
            super(message);
        }
    }

    public static final class VerificationException extends RuntimeException {
        public VerificationException(String message) {
            super(message);
        }
    }
}
