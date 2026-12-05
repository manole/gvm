"""Direct GVM-to-JVM binary .class bytecode compiler (OpenJDK 22+/25 MemorySegment backend).

Compiles verified zero-GC GVM Modules (from .jless / .java / .gvm) directly into standard JVM
.class files (0xCAFEBABE, version 49.0) backed by off-heap GvmRuntime Data Stacks.

- Zero GC allocations inside compiled .jless methods (all refs are packed 64-bit JVM `long`s)
- Full HotSpot C2 JIT compilation & inlining of GvmRuntime off-heap MemorySegment ops
- Auto-generated public Java bridge methods so regular Java classes call .jless classes directly
"""

from __future__ import annotations

from pathlib import Path
import struct
from typing import Optional

from .bytecode import (
    FunctionDef,
    Module,
    Op,
    TypeKind,
    ValueType,
    bits_to_f64,
)
from .verifier import analyze_function, verify_module

RT_INTERNAL = "gvm/runtime/GvmRuntime"
RT_DESC = f"L{RT_INTERNAL};"

# JVM opcodes
OP_NOP = 0x00
OP_ICONST_M1 = 0x02
OP_ICONST_0 = 0x03
OP_ICONST_1 = 0x04
OP_LCONST_0 = 0x09
OP_LCONST_1 = 0x0A
OP_DCONST_0 = 0x0E
OP_DCONST_1 = 0x0F
OP_BIPUSH = 0x10
OP_SIPUSH = 0x11
OP_LDC_W = 0x13
OP_LDC2_W = 0x14
OP_ILOAD = 0x15
OP_LLOAD = 0x16
OP_DLOAD = 0x18
OP_ALOAD = 0x19
OP_LALOAD = 0x2F
OP_ISTORE = 0x36
OP_LSTORE = 0x37
OP_DSTORE = 0x39
OP_ASTORE = 0x3A
OP_LASTORE = 0x50
OP_POP2 = 0x58
OP_DUP = 0x59
OP_DUP2 = 0x5C
OP_LADD = 0x61
OP_DADD = 0x63
OP_LSUB = 0x65
OP_DSUB = 0x67
OP_LMUL = 0x69
OP_DMUL = 0x6B
OP_LDIV = 0x6D
OP_DDIV = 0x6F
OP_LREM = 0x71
OP_LNEG = 0x75
OP_DNEG = 0x77
OP_LAND = 0x7F
OP_LOR = 0x81
OP_I2L = 0x85
OP_L2D = 0x8A
OP_D2L = 0x8F
OP_LCMP = 0x94
OP_DCMPL = 0x97
OP_DCMPG = 0x98
OP_IFEQ = 0x99
OP_IFNE = 0x9A
OP_IFLT = 0x9B
OP_IFGE = 0x9C
OP_IFGT = 0x9D
OP_IFLE = 0x9E
OP_GOTO = 0xA7
OP_IRETURN = 0xAC
OP_LRETURN = 0xAD
OP_DRETURN = 0xAF
OP_ARETURN = 0xB0
OP_RETURN = 0xB1
OP_GETSTATIC = 0xB2
OP_PUTSTATIC = 0xB3
OP_INVOKESTATIC = 0xB8
OP_NEWARRAY = 0xBC
OP_WIDE = 0xC4
OP_GOTO_W = 0xC8

T_LONG = 11

ACC_PUBLIC = 0x0001
ACC_PRIVATE = 0x0002
ACC_STATIC = 0x0008
ACC_FINAL = 0x0010
ACC_SUPER = 0x0020


class ConstantPool:
    def __init__(self) -> None:
        self.entries: list[bytes] = []
        self._cache: dict[tuple, int] = {}
        self._next_idx = 1

    def _add(self, key: tuple, raw: bytes, slots: int = 1) -> int:
        if key in self._cache:
            return self._cache[key]
        idx = self._next_idx
        self._cache[key] = idx
        self.entries.append(raw)
        self._next_idx += slots
        return idx

    def utf8(self, s: str) -> int:
        b = s.encode("utf-8")
        return self._add(("utf8", s), struct.pack(">BH", 1, len(b)) + b)

    def integer(self, v: int) -> int:
        v32 = ((v + (1 << 31)) % (1 << 32)) - (1 << 31)
        return self._add(("int", v32), struct.pack(">Bi", 3, v32))

    def long(self, v: int) -> int:
        return self._add(("long", v), struct.pack(">Bq", 5, v), slots=2)

    def double(self, v: float) -> int:
        bits = struct.unpack(">Q", struct.pack(">d", v))[0]
        return self._add(("double", bits), struct.pack(">Bd", 6, v), slots=2)

    def cls(self, internal_name: str) -> int:
        ni = self.utf8(internal_name)
        return self._add(("cls", internal_name), struct.pack(">BH", 7, ni))

    def string(self, s: str) -> int:
        ui = self.utf8(s)
        return self._add(("str", s), struct.pack(">BH", 8, ui))

    def nat(self, name: str, desc: str) -> int:
        ni = self.utf8(name)
        di = self.utf8(desc)
        return self._add(("nat", name, desc), struct.pack(">BHH", 12, ni, di))

    def fieldref(self, cls_name: str, name: str, desc: str) -> int:
        ci = self.cls(cls_name)
        nti = self.nat(name, desc)
        return self._add(("fref", cls_name, name, desc), struct.pack(">BHH", 9, ci, nti))

    def methodref(self, cls_name: str, name: str, desc: str) -> int:
        ci = self.cls(cls_name)
        nti = self.nat(name, desc)
        return self._add(("mref", cls_name, name, desc), struct.pack(">BHH", 10, ci, nti))

    def serialize(self) -> bytes:
        return struct.pack(">H", self._next_idx) + b"".join(self.entries)


class _CodeBuf:
    def __init__(self, cp: ConstantPool) -> None:
        self.cp = cp
        self.buf = bytearray()

    def pos(self) -> int:
        return len(self.buf)

    def u1(self, v: int) -> None:
        self.buf.append(v & 0xFF)

    def u2(self, v: int) -> None:
        self.buf += struct.pack(">H", v & 0xFFFF)

    def i2(self, v: int) -> None:
        self.buf += struct.pack(">h", v)

    def i4(self, v: int) -> None:
        self.buf += struct.pack(">i", v)

    def push_int(self, v: int) -> None:
        if -1 <= v <= 5:
            self.u1(OP_ICONST_0 + v)
        elif -128 <= v <= 127:
            self.u1(OP_BIPUSH)
            self.buf += struct.pack(">b", v)
        elif -32768 <= v <= 32767:
            self.u1(OP_SIPUSH)
            self.i2(v)
        else:
            self.u1(OP_LDC_W)
            self.u2(self.cp.integer(v))

    def push_long(self, v: int) -> None:
        if v == 0:
            self.u1(OP_LCONST_0)
        elif v == 1:
            self.u1(OP_LCONST_1)
        else:
            self.u1(OP_LDC2_W)
            self.u2(self.cp.long(v))

    def push_double(self, v: float) -> None:
        if v == 0.0 and struct.pack(">d", v) == struct.pack(">d", 0.0):
            self.u1(OP_DCONST_0)
        elif v == 1.0:
            self.u1(OP_DCONST_1)
        else:
            self.u1(OP_LDC2_W)
            self.u2(self.cp.double(v))

    def var_op(self, op: int, slot: int) -> None:
        if slot < 256:
            self.u1(op)
            self.u1(slot)
        else:
            self.u1(OP_WIDE)
            self.u1(op)
            self.u2(slot)

    def invokestatic(self, cls_name: str, name: str, desc: str) -> None:
        self.u1(OP_INVOKESTATIC)
        self.u2(self.cp.methodref(cls_name, name, desc))

    def getstatic(self, cls_name: str, name: str, desc: str) -> None:
        self.u1(OP_GETSTATIC)
        self.u2(self.cp.fieldref(cls_name, name, desc))

    def putstatic(self, cls_name: str, name: str, desc: str) -> None:
        self.u1(OP_PUTSTATIC)
        self.u2(self.cp.fieldref(cls_name, name, desc))

    def emit_cmp_to_long(self, cmp_op: int, branch_op: int) -> None:
        """Emit cmp_op; branch_op +7; lconst_0; goto +4; lconst_1 (pushes 1L if branch taken else 0L)."""
        self.u1(cmp_op)
        self.u1(branch_op)
        self.i2(7)
        self.u1(OP_LCONST_0)
        self.u1(OP_GOTO)
        self.i2(4)
        self.u1(OP_LCONST_1)


def _gvm_jvm_type(vt: ValueType) -> str:
    if vt.kind == TypeKind.VOID:
        return "V"
    if vt.kind == TypeKind.F64:
        return "D"
    return "J"


def _internal_fn_desc(fn: FunctionDef) -> str:
    p = "".join(_gvm_jvm_type(pt) for pt in fn.param_types)
    p += "I" * fn.num_regions
    p += RT_DESC
    r = _gvm_jvm_type(fn.return_types[0]) if fn.return_types else "V"
    return f"({p}){r}"


def _bridge_param_desc(vt: ValueType) -> Optional[str]:
    if vt.kind == TypeKind.I64:
        return "J"
    if vt.kind == TypeKind.F64:
        return "D"
    if vt.kind == TypeKind.BOOL:
        return "Z"
    if vt.is_ref() and vt.elem_kind == TypeKind.I64 and vt.struct_idx == -1:
        return "[J"
    if vt.is_ref_str():
        return "Ljava/lang/String;"
    return None


def _bridge_ret_desc(vt: ValueType) -> Optional[str]:
    if vt.kind == TypeKind.VOID:
        return "V"
    return _bridge_param_desc(vt)


class _MethodRecord:
    def __init__(
        self,
        access: int,
        name: str,
        desc: str,
        code: bytes,
        max_stack: int,
        max_locals: int,
    ) -> None:
        self.access = access
        self.name = name
        self.desc = desc
        self.code = code
        self.max_stack = max_stack
        self.max_locals = max_locals


class JVMClassEmitter:
    def __init__(self, module: Module, class_name: str) -> None:
        self.module = module
        self.class_name = class_name  # JVM internal name e.g. "RBTree" or "pkg/RBTree"
        self.simple_name = class_name.split("/")[-1]
        self.cp = ConstantPool()
        self.methods: list[_MethodRecord] = []

    def emit_class_bytes(self) -> bytes:
        verify_module(self.module)

        if self.module.string_pool:
            self._emit_clinit()

        for fn in self.module.functions:
            self._emit_internal_function(fn)
            self._maybe_emit_public_bridge(fn)

        # Build binary .class file (JVMS 49.0)
        this_cls = self.cp.cls(self.class_name)
        super_cls = self.cp.cls("java/lang/Object")
        code_attr_name = self.cp.utf8("Code")

        # Fields
        fields_raw = bytearray()
        field_count = 0
        if self.module.string_pool:
            field_count = 1
            fn_idx = self.cp.utf8("_gvm$strings")
            fd_idx = self.cp.utf8("[J")
            fields_raw += struct.pack(
                ">HHHH",
                ACC_PRIVATE | ACC_STATIC | ACC_FINAL,
                fn_idx,
                fd_idx,
                0,
            )

        # Methods
        methods_raw = bytearray()
        for m in self.methods:
            name_idx = self.cp.utf8(m.name)
            desc_idx = self.cp.utf8(m.desc)
            # Code attribute body: max_stack(2), max_locals(2), code_len(4), code, exc_len(2), attr_cnt(2)
            code_body = (
                struct.pack(">HHI", m.max_stack, m.max_locals, len(m.code))
                + m.code
                + struct.pack(">HH", 0, 0)
            )
            code_attr = struct.pack(">HI", code_attr_name, len(code_body)) + code_body
            methods_raw += struct.pack(">HHHH", m.access, name_idx, desc_idx, 1) + code_attr

        out = bytearray()
        out += struct.pack(">IHH", 0xCAFEBABE, 0, 49)
        out += self.cp.serialize()
        out += struct.pack(">HHHH", ACC_PUBLIC | ACC_SUPER | ACC_FINAL, this_cls, super_cls, 0)
        out += struct.pack(">H", field_count) + fields_raw
        out += struct.pack(">H", len(self.methods)) + methods_raw
        out += struct.pack(">H", 0)  # class attributes_count = 0
        return bytes(out)

    def _emit_clinit(self) -> None:
        cb = _CodeBuf(self.cp)
        cb.push_int(len(self.module.string_pool))
        cb.u1(OP_NEWARRAY)
        cb.u1(T_LONG)
        for i, s in enumerate(self.module.string_pool):
            cb.u1(OP_DUP)
            cb.push_int(i)
            cb.u1(OP_LDC_W)
            cb.u2(self.cp.string(s))
            cb.invokestatic(RT_INTERNAL, "internStaticString", "(Ljava/lang/String;)J")
            cb.u1(OP_LASTORE)
        cb.putstatic(self.class_name, "_gvm$strings", "[J")
        cb.u1(OP_RETURN)
        self.methods.append(
            _MethodRecord(
                access=ACC_STATIC,
                name="<clinit>",
                desc="()V",
                code=bytes(cb.buf),
                max_stack=6,
                max_locals=0,
            )
        )

    def _emit_internal_function(self, fn: FunctionDef) -> None:
        if len(fn.return_types) > 1:
            raise NotImplementedError(f"JVM backend supports at most 1 return value ({fn.name})")

        states = analyze_function(self.module, fn)
        n_params = len(fn.param_types)
        rt_slot = 2 * n_params + fn.num_regions
        total_locals = rt_slot + 1 + 2 * (len(fn.local_types) - n_params)

        def loc_slot(idx: int) -> int:
            return 2 * idx if idx < n_params else rt_slot + 1 + 2 * (idx - n_params)

        def reg_slot(r: int) -> int:
            return 2 * n_params + r

        cb = _CodeBuf(self.cp)
        pc_offsets: dict[int, int] = {}
        # (bytecode_pos_of_goto_w_opcode, target_gvm_pc)
        patch_sites: list[tuple[int, int]] = []

        max_gvm_stack = max((len(st.stack) for st in states.values()), default=0)
        # Generous safe upper bound: 2 JVM slots per GVM item + call args/regions/rt
        max_jvm_stack = max(16, max_gvm_stack * 2 + 24)

        # Pre-compute jump targets so peephole fusion never merges across a branch target
        jump_targets = {
            ins.arg0 for ins in fn.code if ins.op in (Op.JMP, Op.JMP_IF_FALSE)
        }

        pc = 0
        n_code = len(fn.code)
        while pc < n_code:
            ins = fn.code[pc]
            pc_offsets[pc] = cb.pos()
            if pc not in states:
                pc += 1
                continue
            st = states[pc]
            op = ins.op

            # Peephole fusion: VEC_GET_ELEM_REF followed directly by GET_FIELD
            if (
                op == Op.VEC_GET_ELEM_REF
                and pc + 1 < n_code
                and (pc + 1) not in jump_targets
                and fn.code[pc + 1].op == Op.GET_FIELD
            ):
                nxt = fn.code[pc + 1]
                st_def = self.module.structs[ins.arg0]
                ftype = st_def.fields[nxt.arg0].vtype
                cb.push_int(st_def.byte_size)
                cb.push_int(nxt.arg1)
                cb.var_op(OP_ALOAD, rt_slot)
                if ftype.kind == TypeKind.F64:
                    cb.invokestatic(RT_INTERNAL, "vecGetStructFieldF64", f"(JJII{RT_DESC})D")
                else:
                    cb.invokestatic(RT_INTERNAL, "vecGetStructField", f"(JJII{RT_DESC})J")
                pc += 2
                continue

            if op == Op.PUSH_I64:
                cb.push_long(ins.arg0)
            elif op == Op.PUSH_F64:
                cb.push_double(bits_to_f64(ins.arg0))
            elif op == Op.PUSH_BOOL:
                cb.push_long(1 if ins.arg0 else 0)
            elif op == Op.POP:
                cb.u1(OP_POP2)
            elif op == Op.DUP:
                cb.u1(OP_DUP2)
            elif op == Op.LOAD_LOCAL:
                vt = fn.local_types[ins.arg0]
                cb.var_op(OP_DLOAD if vt.kind == TypeKind.F64 else OP_LLOAD, loc_slot(ins.arg0))
            elif op == Op.STORE_LOCAL:
                vt = fn.local_types[ins.arg0]
                cb.var_op(OP_DSTORE if vt.kind == TypeKind.F64 else OP_LSTORE, loc_slot(ins.arg0))

            # Integer arithmetic & logic
            elif op == Op.ADD:
                cb.u1(OP_LADD)
            elif op == Op.SUB:
                cb.u1(OP_LSUB)
            elif op == Op.MUL:
                cb.u1(OP_LMUL)
            elif op == Op.DIV:
                cb.u1(OP_LDIV)
            elif op == Op.MOD:
                cb.u1(OP_LREM)
            elif op == Op.NEG:
                cb.u1(OP_LNEG)
            elif op == Op.EQ:
                cb.emit_cmp_to_long(OP_LCMP, OP_IFEQ)
            elif op == Op.NEQ:
                cb.emit_cmp_to_long(OP_LCMP, OP_IFNE)
            elif op == Op.LT:
                cb.emit_cmp_to_long(OP_LCMP, OP_IFLT)
            elif op == Op.LE:
                cb.emit_cmp_to_long(OP_LCMP, OP_IFLE)
            elif op == Op.GT:
                cb.emit_cmp_to_long(OP_LCMP, OP_IFGT)
            elif op == Op.GE:
                cb.emit_cmp_to_long(OP_LCMP, OP_IFGE)
            elif op == Op.NOT:
                cb.u1(OP_LCONST_0)
                cb.emit_cmp_to_long(OP_LCMP, OP_IFEQ)
            elif op == Op.AND:
                cb.u1(OP_LAND)
            elif op == Op.OR:
                cb.u1(OP_LOR)

            # Float64 ops
            elif op == Op.FADD:
                cb.u1(OP_DADD)
            elif op == Op.FSUB:
                cb.u1(OP_DSUB)
            elif op == Op.FMUL:
                cb.u1(OP_DMUL)
            elif op == Op.FDIV:
                cb.u1(OP_DDIV)
            elif op == Op.FNEG:
                cb.u1(OP_DNEG)
            elif op == Op.FEQ:
                cb.emit_cmp_to_long(OP_DCMPG, OP_IFEQ)
            elif op == Op.FNEQ:
                cb.emit_cmp_to_long(OP_DCMPL, OP_IFNE)
            elif op == Op.FLT:
                cb.emit_cmp_to_long(OP_DCMPG, OP_IFLT)
            elif op == Op.FLE:
                cb.emit_cmp_to_long(OP_DCMPG, OP_IFLE)
            elif op == Op.FGT:
                cb.emit_cmp_to_long(OP_DCMPL, OP_IFGT)
            elif op == Op.FGE:
                cb.emit_cmp_to_long(OP_DCMPL, OP_IFGE)
            elif op == Op.I64_TO_F64:
                cb.u1(OP_L2D)
            elif op == Op.F64_TO_I64:
                cb.u1(OP_D2L)

            # Control flow
            elif op == Op.JMP:
                site = cb.pos()
                cb.u1(OP_GOTO_W)
                cb.i4(0)
                patch_sites.append((site, ins.arg0))
            elif op == Op.JMP_IF_FALSE:
                cb.u1(OP_LCONST_0)
                cb.u1(OP_LCMP)
                cb.u1(OP_IFNE)
                cb.i2(8)  # skip 3B ifne + 5B goto_w = 8 bytes
                site = cb.pos()
                cb.u1(OP_GOTO_W)
                cb.i4(0)
                patch_sites.append((site, ins.arg0))

            # Regions
            elif op == Op.MARK:
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "mark", f"(I{RT_DESC})V")
            elif op == Op.RESET:
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "reset", f"(I{RT_DESC})V")

            # Inline structs
            elif op == Op.ALLOC_STRUCT:
                sz = self.module.structs[ins.arg1].byte_size
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.push_int(sz)
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "allocStruct", f"(II{RT_DESC})J")
            elif op == Op.GET_FIELD:
                ref_vt = st.stack[-1].vtype
                ftype = self.module.structs[ref_vt.struct_idx].fields[ins.arg0].vtype
                cb.push_int(ins.arg1)
                cb.var_op(OP_ALOAD, rt_slot)
                if ftype.kind == TypeKind.F64:
                    cb.invokestatic(RT_INTERNAL, "getFieldF64", f"(JI{RT_DESC})D")
                else:
                    cb.invokestatic(RT_INTERNAL, "getField", f"(JI{RT_DESC})J")
            elif op == Op.SET_FIELD:
                val_vt = st.stack[-1].vtype
                cb.push_int(ins.arg1)
                cb.var_op(OP_ALOAD, rt_slot)
                if val_vt.kind == TypeKind.F64:
                    cb.invokestatic(RT_INTERNAL, "setFieldF64", f"(JDI{RT_DESC})V")
                else:
                    cb.invokestatic(RT_INTERNAL, "setField", f"(JJI{RT_DESC})V")
            elif op == Op.GET_SUBSTRUCT_REF:
                if ins.arg1 != 0:
                    cb.push_long(ins.arg1)
                    cb.u1(OP_LADD)
            elif op == Op.COPY_STRUCT:
                sz = self.module.structs[ins.arg0].byte_size
                cb.push_int(sz)
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "copyStruct", f"(JJI{RT_DESC})V")

            # Vectors (ArrayList<T>)
            elif op in (Op.VEC_OPEN_I64, Op.VEC_OPEN_F64, Op.VEC_OPEN_STRUCT):
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecOpen", f"(I{RT_DESC})J")
            elif op == Op.VEC_PUSH_I64:
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecPushI64", f"(JI{RT_DESC})V")
            elif op == Op.VEC_PUSH_F64:
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecPushF64", f"(DI{RT_DESC})V")
            elif op == Op.VEC_PUSH_STRUCT:
                sz = self.module.structs[ins.arg1].byte_size
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.push_int(sz)
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecPushStruct", f"(JII{RT_DESC})V")
            elif op == Op.VEC_CLOSE:
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecClose", f"(I{RT_DESC})V")
            elif op == Op.VEC_LEN:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecLen", f"(J{RT_DESC})J")
            elif op == Op.VEC_GET_I64:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecGetI64", f"(JJ{RT_DESC})J")
            elif op == Op.VEC_SET_I64:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecSetI64", f"(JJJ{RT_DESC})V")
            elif op == Op.VEC_GET_F64:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecGetF64", f"(JJ{RT_DESC})D")
            elif op == Op.VEC_SET_F64:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecSetF64", f"(JJD{RT_DESC})V")
            elif op == Op.VEC_GET_ELEM_REF:
                sz = self.module.structs[ins.arg0].byte_size
                cb.push_int(sz)
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "vecGetElemRef", f"(JJI{RT_DESC})J")

            # Strings
            elif op == Op.PUSH_STR_LIT:
                cb.getstatic(self.class_name, "_gvm$strings", "[J")
                cb.push_int(ins.arg0)
                cb.u1(OP_LALOAD)
            elif op == Op.STR_CONCAT:
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "strConcat", f"(JJI{RT_DESC})J")
            elif op == Op.STR_LEN:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "strLen", f"(J{RT_DESC})J")
            elif op == Op.STR_EQ:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "strEq", f"(JJ{RT_DESC})J")

            # Maps
            elif op == Op.MAP_NEW:
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.push_int(ins.arg1)
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "mapNew", f"(II{RT_DESC})J")
            elif op == Op.MAP_SET:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "mapSet", f"(JJJ{RT_DESC})V")
            elif op == Op.MAP_GET:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "mapGet", f"(JJ{RT_DESC})J")
            elif op == Op.MAP_LEN:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "mapLen", f"(J{RT_DESC})J")
            elif op == Op.MAP_DELETE:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "mapDelete", f"(JJ{RT_DESC})V")

            # Closed interfaces (inline tagged unions)
            elif op == Op.UNION_PACK:
                uidx, tag = ins.arg1 >> 8, ins.arg1 & 0xFF
                udef = self.module.unions[uidx]
                src_sz = self.module.structs[udef.impl_structs[tag]].byte_size
                cb.var_op(OP_ILOAD, reg_slot(ins.arg0))
                cb.push_int(udef.byte_size)
                cb.push_int(tag)
                cb.push_int(src_sz)
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "unionPack", f"(JIIII{RT_DESC})J")
            elif op == Op.UNION_TAG:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "unionTag", f"(J{RT_DESC})J")
            elif op == Op.UNION_UNPACK:
                cb.push_long(8)
                cb.u1(OP_LADD)

            # Calls & returns
            elif op == Op.INVOKE:
                callee = self.module.functions[ins.arg0]
                for cr in ins.region_map:
                    cb.var_op(OP_ILOAD, reg_slot(cr))
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(self.class_name, f"_gvm${callee.name}", _internal_fn_desc(callee))
            elif op == Op.RET:
                if fn.return_types[0].kind == TypeKind.F64:
                    cb.u1(OP_DRETURN)
                else:
                    cb.u1(OP_LRETURN)
            elif op == Op.RET_VOID:
                cb.u1(OP_RETURN)

            # Printing
            elif op == Op.PRINT_I64:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "printI64", f"(J{RT_DESC})V")
            elif op == Op.PRINT_F64:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "printF64", f"(D{RT_DESC})V")
            elif op == Op.PRINT_BOOL:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "printBool", f"(J{RT_DESC})V")
            elif op == Op.PRINT_STR:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "printStr", f"(J{RT_DESC})V")
            elif op == Op.PRINT_VEC_I64:
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "printVecI64", f"(J{RT_DESC})V")
            else:
                raise NotImplementedError(f"Unsupported GVM opcode in JVM backend: {op}")
            pc += 1

        # Patch all 32-bit jump targets
        for site, target_pc in patch_sites:
            delta = pc_offsets[target_pc] - site
            struct.pack_into(">i", cb.buf, site + 1, delta)

        self.methods.append(
            _MethodRecord(
                access=ACC_PUBLIC | ACC_STATIC,
                name=f"_gvm${fn.name}",
                desc=_internal_fn_desc(fn),
                code=bytes(cb.buf),
                max_stack=max_jvm_stack,
                max_locals=total_locals,
            )
        )

    def _maybe_emit_public_bridge(self, fn: FunctionDef) -> None:
        # Entry point `public static void main(String[] args)`
        if fn.name == "main":
            cb = _CodeBuf(self.cp)
            cb.invokestatic(RT_INTERNAL, "current", f"(){RT_DESC}")
            cb.var_op(OP_ASTORE, 1)
            for r in range(fn.num_regions):
                cb.push_int(r)
            cb.var_op(OP_ALOAD, 1)
            cb.invokestatic(self.class_name, "_gvm$main", _internal_fn_desc(fn))
            cb.u1(OP_RETURN)
            self.methods.append(
                _MethodRecord(
                    access=ACC_PUBLIC | ACC_STATIC,
                    name="main",
                    desc="([Ljava/lang/String;)V",
                    code=bytes(cb.buf),
                    max_stack=fn.num_regions + 4,
                    max_locals=2,
                )
            )
            return

        # Export static methods belonging to the primary class: `<ClassName>__<method>`
        prefix = f"{self.simple_name}__"
        if not fn.name.startswith(prefix):
            return
        java_name = fn.name[len(prefix):]
        if java_name.startswith("init_"):
            return

        if len(fn.return_types) > 1:
            return
        ret_vt = fn.return_types[0] if fn.return_types else ValueType.void()
        ret_desc = _bridge_ret_desc(ret_vt)
        if ret_desc is None:
            return

        param_descs: list[str] = []
        for pt in fn.param_types:
            pd = _bridge_param_desc(pt)
            if pd is None:
                return
            param_descs.append(pd)

        bridge_desc = f"({''.join(param_descs)}){ret_desc}"
        cb = _CodeBuf(self.cp)

        # Compute incoming Java parameter slots
        in_slots: list[int] = []
        next_slot = 0
        for pd in param_descs:
            in_slots.append(next_slot)
            next_slot += 2 if pd in ("J", "D") else 1

        rt_slot = next_slot
        next_slot += 1
        cb.invokestatic(RT_INTERNAL, "current", f"(){RT_DESC}")
        cb.var_op(OP_ASTORE, rt_slot)

        # Marshal any reference inputs onto their respective Data Stacks (under MARK)
        marked_regions: list[int] = []
        marshaled_slots: dict[int, int] = {}
        for i, pt in enumerate(fn.param_types):
            if pt.is_ref() and pt.region >= 0:
                cb.push_int(pt.region)
                cb.var_op(OP_ALOAD, rt_slot)
                cb.invokestatic(RT_INTERNAL, "mark", f"(I{RT_DESC})V")
                marked_regions.append(pt.region)

                cb.var_op(OP_ALOAD, in_slots[i])
                cb.push_int(pt.region)
                cb.var_op(OP_ALOAD, rt_slot)
                if pt.is_ref_str():
                    cb.invokestatic(RT_INTERNAL, "copyStrToStack", f"(Ljava/lang/String;I{RT_DESC})J")
                else:
                    cb.invokestatic(RT_INTERNAL, "copyLongArrayToStack", f"([JI{RT_DESC})J")
                mslot = next_slot
                next_slot += 2
                cb.var_op(OP_LSTORE, mslot)
                marshaled_slots[i] = mslot

        # If returning a reference (vec<i64> or str), MARK its caller-owned r_out before calling
        if ret_vt.is_ref() and ret_vt.region >= 0:
            cb.push_int(ret_vt.region)
            cb.var_op(OP_ALOAD, rt_slot)
            cb.invokestatic(RT_INTERNAL, "mark", f"(I{RT_DESC})V")
            marked_regions.append(ret_vt.region)

        # Push GVM call arguments
        for i, (pt, pd) in enumerate(zip(fn.param_types, param_descs)):
            if i in marshaled_slots:
                cb.var_op(OP_LLOAD, marshaled_slots[i])
            elif pd == "J":
                cb.var_op(OP_LLOAD, in_slots[i])
            elif pd == "D":
                cb.var_op(OP_DLOAD, in_slots[i])
            elif pd == "Z":
                cb.var_op(OP_ILOAD, in_slots[i])
                cb.u1(OP_I2L)

        for r in range(fn.num_regions):
            cb.push_int(r)
        cb.var_op(OP_ALOAD, rt_slot)
        cb.invokestatic(self.class_name, f"_gvm${fn.name}", _internal_fn_desc(fn))

        # Materialize return value (if any) before RESETting marked regions
        ret_local = -1
        if ret_vt.kind != TypeKind.VOID:
            if ret_vt.is_ref():
                cb.var_op(OP_ALOAD, rt_slot)
                if ret_vt.is_ref_str():
                    cb.invokestatic(RT_INTERNAL, "copyStrToJava", f"(J{RT_DESC})Ljava/lang/String;")
                else:
                    cb.invokestatic(RT_INTERNAL, "copyVecI64ToJava", f"(J{RT_DESC})[J")
                if marked_regions:
                    ret_local = next_slot
                    next_slot += 1
                    cb.var_op(OP_ASTORE, ret_local)
            elif marked_regions:
                ret_local = next_slot
                next_slot += 2
                cb.var_op(OP_DSTORE if ret_vt.kind == TypeKind.F64 else OP_LSTORE, ret_local)

        # O(1) RESET all bridge-marked regions
        for r in reversed(marked_regions):
            cb.push_int(r)
            cb.var_op(OP_ALOAD, rt_slot)
            cb.invokestatic(RT_INTERNAL, "reset", f"(I{RT_DESC})V")

        # Return to regular Java caller
        if ret_vt.kind == TypeKind.VOID:
            cb.u1(OP_RETURN)
        elif ret_vt.is_ref():
            if ret_local >= 0:
                cb.var_op(OP_ALOAD, ret_local)
            cb.u1(OP_ARETURN)
        elif ret_vt.kind == TypeKind.F64:
            if ret_local >= 0:
                cb.var_op(OP_DLOAD, ret_local)
            cb.u1(OP_DRETURN)
        elif ret_vt.kind == TypeKind.BOOL:
            if ret_local >= 0:
                cb.var_op(OP_LLOAD, ret_local)
            cb.u1(OP_LCONST_0)
            cb.u1(OP_LCMP)
            cb.u1(OP_IFEQ)
            cb.i2(7)
            cb.u1(OP_ICONST_1)
            cb.u1(OP_GOTO)
            cb.i2(4)
            cb.u1(OP_ICONST_0)
            cb.u1(OP_IRETURN)
        else:
            if ret_local >= 0:
                cb.var_op(OP_LLOAD, ret_local)
            cb.u1(OP_LRETURN)

        self.methods.append(
            _MethodRecord(
                access=ACC_PUBLIC | ACC_STATIC,
                name=java_name,
                desc=bridge_desc,
                code=bytes(cb.buf),
                max_stack=max(16, len(fn.param_types) * 2 + fn.num_regions + 6),
                max_locals=next_slot + 2,
            )
        )


def compile_module_to_class(module: Module, class_name: str) -> bytes:
    """Compile a verified GVM Module into a JVM .class binary."""
    return JVMClassEmitter(module, class_name).emit_class_bytes()


def emit_class_file(module: Module, class_name: str, out_dir: str | Path) -> Path:
    """Write a compiled JVM .class binary to `<out_dir>/<class_name>.class`."""
    data = compile_module_to_class(module, class_name)
    out_path = Path(out_dir) / f"{class_name}.class"
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(data)
    return out_path
