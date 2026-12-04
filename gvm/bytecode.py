"""GVM v0.2 bytecode ISA, inline layouts (nested structs, tagged unions, maps, strings), binary codec, and disassembler."""

from __future__ import annotations

from dataclasses import dataclass, field
from enum import IntEnum
import struct

MAGIC = b"GVM\x02"
NUM_DATA_STACKS = 8
STATIC_STACK_ID = 0xFE  # Read-only static segment (string literals)
SLOT_SIZE = 8           # 64-bit aligned primitive slots


class TypeKind(IntEnum):
    VOID = 0
    I64 = 1
    F64 = 2
    BOOL = 3
    STRUCT = 4
    VEC = 5
    STR = 6
    MAP = 7
    UNION = 8
    REF = 9


@dataclass(frozen=True)
class ValueType:
    kind: TypeKind
    struct_idx: int = -1        # STRUCT/UNION index, or REF target struct/union index
    elem_kind: int = -1         # For REF: TypeKind of target (STRUCT, VEC, STR, MAP, UNION, I64-vec)
    region: int = -1            # For REF: region index (-1 = static / wildcard)

    @staticmethod
    def void() -> "ValueType":
        return ValueType(TypeKind.VOID)

    @staticmethod
    def i64() -> "ValueType":
        return ValueType(TypeKind.I64)

    @staticmethod
    def f64() -> "ValueType":
        return ValueType(TypeKind.F64)

    @staticmethod
    def boolean() -> "ValueType":
        return ValueType(TypeKind.BOOL)

    @staticmethod
    def struct_val(struct_idx: int) -> "ValueType":
        """Inline struct value type (used for nested struct fields)."""
        return ValueType(TypeKind.STRUCT, struct_idx=struct_idx)

    @staticmethod
    def ref_struct(region: int, struct_idx: int) -> "ValueType":
        return ValueType(TypeKind.REF, struct_idx=struct_idx, elem_kind=TypeKind.STRUCT, region=region)

    @staticmethod
    def ref_union(region: int, union_idx: int) -> "ValueType":
        return ValueType(TypeKind.REF, struct_idx=union_idx, elem_kind=TypeKind.UNION, region=region)

    @staticmethod
    def ref_vec_i64(region: int) -> "ValueType":
        return ValueType(TypeKind.REF, elem_kind=TypeKind.I64, region=region)

    @staticmethod
    def ref_vec_f64(region: int) -> "ValueType":
        return ValueType(TypeKind.REF, elem_kind=TypeKind.F64, region=region)

    @staticmethod
    def ref_vec_struct(region: int, struct_idx: int) -> "ValueType":
        return ValueType(TypeKind.REF, struct_idx=struct_idx, elem_kind=TypeKind.VEC, region=region)

    @staticmethod
    def ref_str(region: int = -1) -> "ValueType":
        return ValueType(TypeKind.REF, elem_kind=TypeKind.STR, region=region)

    @staticmethod
    def ref_map_i64(region: int) -> "ValueType":
        return ValueType(TypeKind.REF, elem_kind=TypeKind.MAP, region=region)

    def is_ref(self) -> bool:
        return self.kind == TypeKind.REF

    def is_ref_vec(self) -> bool:
        return self.kind == TypeKind.REF and (
            (self.elem_kind in (TypeKind.I64, TypeKind.F64) and self.struct_idx == -1)
            or self.elem_kind == TypeKind.VEC
        )

    def is_ref_struct(self) -> bool:
        return self.kind == TypeKind.REF and self.elem_kind == TypeKind.STRUCT

    def is_ref_union(self) -> bool:
        return self.kind == TypeKind.REF and self.elem_kind == TypeKind.UNION

    def is_ref_str(self) -> bool:
        return self.kind == TypeKind.REF and self.elem_kind == TypeKind.STR

    def is_ref_map(self) -> bool:
        return self.kind == TypeKind.REF and self.elem_kind == TypeKind.MAP

    def with_region(self, region: int) -> "ValueType":
        return ValueType(self.kind, self.struct_idx, self.elem_kind, region)

    def fmt(self, structs: list["StructDef"], unions: list["UnionDef"] | None = None) -> str:
        unions = unions or []
        if self.kind == TypeKind.VOID:
            return "void"
        if self.kind == TypeKind.I64:
            return "i64"
        if self.kind == TypeKind.F64:
            return "f64"
        if self.kind == TypeKind.BOOL:
            return "bool"
        if self.kind == TypeKind.STRUCT:
            name = structs[self.struct_idx].name if 0 <= self.struct_idx < len(structs) else f"#{self.struct_idx}"
            return f"inline {name}"
        if self.kind == TypeKind.REF:
            r = "static" if self.region == -1 else f"r{self.region}"
            if self.elem_kind == TypeKind.STRUCT:
                name = structs[self.struct_idx].name if 0 <= self.struct_idx < len(structs) else f"#{self.struct_idx}"
                return f"ref<{r}, {name}>"
            if self.elem_kind == TypeKind.UNION:
                name = unions[self.struct_idx].name if 0 <= self.struct_idx < len(unions) else f"u#{self.struct_idx}"
                return f"ref<{r}, union {name}>"
            if self.elem_kind == TypeKind.I64:
                return f"ref<{r}, vec<i64>>"
            if self.elem_kind == TypeKind.F64:
                return f"ref<{r}, vec<f64>>"
            if self.elem_kind == TypeKind.VEC:
                name = structs[self.struct_idx].name if 0 <= self.struct_idx < len(structs) else f"#{self.struct_idx}"
                return f"ref<{r}, vec<{name}>>"
            if self.elem_kind == TypeKind.STR:
                return f"ref<{r}, str>"
            if self.elem_kind == TypeKind.MAP:
                return f"ref<{r}, map<i64,i64>>"
        return f"type({self.kind})"


@dataclass
class FieldDef:
    name: str
    vtype: ValueType
    offset: int = 0
    byte_size: int = SLOT_SIZE


@dataclass
class StructDef:
    name: str
    fields: list[FieldDef] = field(default_factory=list)
    byte_size: int = 0

    def compute_layout(self, all_structs: list["StructDef"] | None = None) -> None:
        all_structs = all_structs or []
        offset = 0
        for f in self.fields:
            f.offset = offset
            if f.vtype.kind == TypeKind.STRUCT:
                child = all_structs[f.vtype.struct_idx]
                if child.byte_size == 0:
                    child.compute_layout(all_structs)
                f.byte_size = child.byte_size
            else:
                f.byte_size = SLOT_SIZE
            offset += f.byte_size
        self.byte_size = max(offset, SLOT_SIZE)

    def field_index(self, name: str) -> int:
        for i, f in enumerate(self.fields):
            if f.name == name:
                return i
        raise KeyError(f"Struct {self.name} has no field '{name}'")


@dataclass
class UnionDef:
    """Closed interface represented as a fixed-size inline tagged union: [tag: u64][payload_bytes]."""
    name: str
    impl_structs: list[int] = field(default_factory=list)
    byte_size: int = SLOT_SIZE

    def compute_layout(self, all_structs: list[StructDef]) -> None:
        max_payload = max((all_structs[si].byte_size for si in self.impl_structs), default=SLOT_SIZE)
        self.byte_size = SLOT_SIZE + max_payload


class Op(IntEnum):
    # Constants & locals
    PUSH_I64 = 0x01
    PUSH_F64 = 0x02          # arg0 = IEEE-754 double bits (as signed int64)
    PUSH_BOOL = 0x03
    LOAD_LOCAL = 0x04
    STORE_LOCAL = 0x05
    POP = 0x06
    DUP = 0x07

    # Integer arithmetic & logic
    ADD = 0x10
    SUB = 0x11
    MUL = 0x12
    DIV = 0x13
    MOD = 0x14
    NEG = 0x15
    EQ = 0x16
    NEQ = 0x17
    LT = 0x18
    LE = 0x19
    GT = 0x1A
    GE = 0x1B
    NOT = 0x1C
    AND = 0x1D
    OR = 0x1E

    # Float64 arithmetic & comparisons
    FADD = 0x50
    FSUB = 0x51
    FMUL = 0x52
    FDIV = 0x53
    FNEG = 0x54
    FEQ = 0x55
    FNEQ = 0x56
    FLT = 0x57
    FLE = 0x58
    FGT = 0x59
    FGE = 0x5A
    I64_TO_F64 = 0x5B
    F64_TO_I64 = 0x5C

    # Control flow
    JMP = 0x20
    JMP_IF_FALSE = 0x21
    INVOKE = 0x22
    RET = 0x23               # Returns len(fn.return_types) values (0 for void)
    RET_VOID = 0x24

    # Region & Data Stack operations
    MARK = 0x30              # arg0 = region_id
    RESET = 0x31             # arg0 = region_id
    ALLOC_STRUCT = 0x32      # arg0 = region_id, arg1 = struct_idx
    GET_FIELD = 0x33         # arg0 = field_idx (primitive 8B field)
    SET_FIELD = 0x34         # arg0 = field_idx (primitive 8B field)
    GET_SUBSTRUCT_REF = 0x3E # arg0 = field_idx (nested inline struct -> ref<r, ChildStruct>)
    COPY_STRUCT = 0x3F       # arg0 = struct_idx (pops src_ref, pops dst_ref, copies inline bytes)

    VEC_OPEN_I64 = 0x35      # arg0 = region_id
    VEC_OPEN_F64 = 0x60      # arg0 = region_id
    VEC_OPEN_STRUCT = 0x36   # arg0 = region_id, arg1 = struct_idx
    VEC_PUSH_I64 = 0x37      # arg0 = region_id
    VEC_PUSH_F64 = 0x61      # arg0 = region_id
    VEC_PUSH_STRUCT = 0x38   # arg0 = region_id, arg1 = struct_idx
    VEC_CLOSE = 0x39         # arg0 = region_id
    VEC_LEN = 0x3A
    VEC_GET_I64 = 0x3B
    VEC_SET_I64 = 0x3C
    VEC_GET_F64 = 0x62
    VEC_SET_F64 = 0x63
    VEC_GET_ELEM_REF = 0x3D  # arg0 = struct_idx

    # Strings (inline UTF-8 on Static segment or Data Stack)
    PUSH_STR_LIT = 0x70      # arg0 = string_pool index -> ref<static, str>
    STR_CONCAT = 0x71        # arg0 = region_id (pops b, pops a -> ref<r, str>)
    STR_LEN = 0x72
    STR_EQ = 0x73

    # Flat inline hash map<i64, i64> on Data Stack
    MAP_NEW = 0x78           # arg0 = region_id, arg1 = capacity -> ref<r, map>
    MAP_SET = 0x79           # pops val, pops key, pops map_ref
    MAP_GET = 0x7A           # pops key, pops map_ref -> pushes val (0 if absent)
    MAP_LEN = 0x7B           # pops map_ref -> pushes i64 count
    MAP_DELETE = 0x7C        # pops key, pops map_ref

    # Closed interface / inline tagged union ops
    UNION_PACK = 0x80        # arg0 = region_id, arg1 = (union_idx << 8) | tag_idx; pops ref<_, struct> -> ref<r, union>
    UNION_TAG = 0x81         # pops ref<r, union> -> pushes i64 tag
    UNION_UNPACK = 0x82      # arg0 = struct_idx; pops ref<r, union> -> pushes ref<r, struct> (offset + 8)

    # Diagnostics / I/O
    PRINT_I64 = 0x40
    PRINT_F64 = 0x42
    PRINT_BOOL = 0x43
    PRINT_STR = 0x44
    PRINT_VEC_I64 = 0x41


@dataclass
class Instruction:
    op: Op
    arg0: int = 0
    arg1: int = 0
    region_map: tuple[int, ...] = ()


@dataclass
class FunctionDef:
    name: str
    num_regions: int
    param_types: list[ValueType]
    return_types: list[ValueType]
    local_types: list[ValueType]
    code: list[Instruction] = field(default_factory=list)

    @property
    def return_type(self) -> ValueType:
        return self.return_types[0] if self.return_types else ValueType.void()


@dataclass
class Module:
    structs: list[StructDef] = field(default_factory=list)
    unions: list[UnionDef] = field(default_factory=list)
    string_pool: list[str] = field(default_factory=list)
    functions: list[FunctionDef] = field(default_factory=list)
    entry_func: int = 0

    def func_index(self, name: str) -> int:
        for i, fn in enumerate(self.functions):
            if fn.name == name:
                return i
        raise KeyError(f"Function '{name}' not found")


# ---------------------------------------------------------------------------
# Float64 bit-casting helpers
# ---------------------------------------------------------------------------

def f64_to_bits(val: float) -> int:
    return struct.unpack("<q", struct.pack("<d", val))[0]


def bits_to_f64(bits: int) -> float:
    return struct.unpack("<d", struct.pack("<q", bits))[0]


# ---------------------------------------------------------------------------
# Disassembler
# ---------------------------------------------------------------------------

def disassemble(module: Module) -> str:
    lines: list[str] = []
    if module.structs:
        lines.append("; === Structs (Inline Layouts) ===")
        for i, st in enumerate(module.structs):
            fdesc = ", ".join(
                f"{f.name}: {f.vtype.fmt(module.structs, module.unions)}@{f.offset}"
                for f in st.fields
            )
            lines.append(f"struct #{i} {st.name} (size={st.byte_size}B) {{ {fdesc} }}")
        lines.append("")

    if module.unions:
        lines.append("; === Closed Interfaces (Inline Tagged Unions) ===")
        for i, u in enumerate(module.unions):
            impls = ", ".join(f"{t}={module.structs[si].name}" for t, si in enumerate(u.impl_structs))
            lines.append(f"union #{i} {u.name} (size={u.byte_size}B) [{impls}]")
        lines.append("")

    for fi, fn in enumerate(module.functions):
        rparams = ", ".join(f"r{i}" for i in range(fn.num_regions))
        params = ", ".join(
            f"p{i}: {t.fmt(module.structs, module.unions)}" for i, t in enumerate(fn.param_types)
        )
        if not fn.return_types:
            ret_str = "void"
        elif len(fn.return_types) == 1:
            ret_str = fn.return_types[0].fmt(module.structs, module.unions)
        else:
            ret_str = "(" + ", ".join(t.fmt(module.structs, module.unions) for t in fn.return_types) + ")"
        entry_tag = " [entry]" if fi == module.entry_func else ""
        lines.append(f"fn #{fi} {fn.name}<{rparams}>({params}) -> {ret_str}{entry_tag}:")
        for pc, ins in enumerate(fn.code):
            opname = ins.op.name
            if ins.op == Op.INVOKE:
                callee = module.functions[ins.arg0].name if 0 <= ins.arg0 < len(module.functions) else f"#{ins.arg0}"
                rmap = ", ".join(f"r{r}" for r in ins.region_map)
                extra = f" {callee} [{rmap}]"
            elif ins.op == Op.PUSH_F64:
                extra = f" {bits_to_f64(ins.arg0)}"
            elif ins.op == Op.PUSH_STR_LIT:
                extra = f" {module.string_pool[ins.arg0]!r}"
            elif ins.op in (Op.MARK, Op.RESET, Op.VEC_OPEN_I64, Op.VEC_OPEN_F64,
                            Op.VEC_PUSH_I64, Op.VEC_PUSH_F64, Op.VEC_CLOSE, Op.STR_CONCAT):
                extra = f" r{ins.arg0}"
            elif ins.op == Op.MAP_NEW:
                extra = f" r{ins.arg0}, cap={ins.arg1}"
            elif ins.op == Op.UNION_PACK:
                uidx, tag = ins.arg1 >> 8, ins.arg1 & 0xFF
                uname = module.unions[uidx].name if 0 <= uidx < len(module.unions) else f"u#{uidx}"
                extra = f" r{ins.arg0}, {uname}[tag={tag}]"
            elif ins.op in (Op.ALLOC_STRUCT, Op.VEC_OPEN_STRUCT, Op.VEC_PUSH_STRUCT):
                sname = module.structs[ins.arg1].name if 0 <= ins.arg1 < len(module.structs) else f"#{ins.arg1}"
                extra = f" r{ins.arg0}, {sname}"
            elif ins.op in (Op.PUSH_I64, Op.PUSH_BOOL, Op.LOAD_LOCAL, Op.STORE_LOCAL,
                            Op.JMP, Op.JMP_IF_FALSE, Op.GET_FIELD, Op.SET_FIELD,
                            Op.GET_SUBSTRUCT_REF, Op.COPY_STRUCT, Op.VEC_GET_ELEM_REF,
                            Op.UNION_UNPACK):
                extra = f" {ins.arg0}"
            else:
                extra = ""
            lines.append(f"  {pc:04d}: {opname}{extra}")
        lines.append("")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# Binary .gvm v2 Codec
# ---------------------------------------------------------------------------

def _pack_str(buf: bytearray, s: str) -> None:
    b = s.encode("utf-8")
    buf += struct.pack("<H", len(b))
    buf += b


def _unpack_str(data: bytes, pos: int) -> tuple[str, int]:
    (n,) = struct.unpack_from("<H", data, pos)
    pos += 2
    return data[pos:pos + n].decode("utf-8"), pos + n


def _pack_vtype(buf: bytearray, vt: ValueType) -> None:
    buf += struct.pack("<Bhhb", int(vt.kind), vt.struct_idx, vt.elem_kind, vt.region)


def _unpack_vtype(data: bytes, pos: int) -> tuple[ValueType, int]:
    kind, sidx, ekind, reg = struct.unpack_from("<Bhhb", data, pos)
    return ValueType(TypeKind(kind), sidx, ekind, reg), pos + 6


def serialize_module(module: Module) -> bytes:
    buf = bytearray()
    buf += MAGIC
    buf += struct.pack(
        "<HHHHH",
        len(module.structs),
        len(module.unions),
        len(module.string_pool),
        len(module.functions),
        module.entry_func,
    )

    for st in module.structs:
        _pack_str(buf, st.name)
        buf += struct.pack("<H", len(st.fields))
        for f in st.fields:
            _pack_str(buf, f.name)
            _pack_vtype(buf, f.vtype)

    for u in module.unions:
        _pack_str(buf, u.name)
        buf += struct.pack("<H", len(u.impl_structs))
        for si in u.impl_structs:
            buf += struct.pack("<H", si)

    for s in module.string_pool:
        _pack_str(buf, s)

    for fn in module.functions:
        _pack_str(buf, fn.name)
        buf += struct.pack(
            "<BHHH",
            fn.num_regions,
            len(fn.param_types),
            len(fn.return_types),
            len(fn.local_types),
        )
        for pt in fn.param_types:
            _pack_vtype(buf, pt)
        for rt in fn.return_types:
            _pack_vtype(buf, rt)
        for lt in fn.local_types:
            _pack_vtype(buf, lt)
        buf += struct.pack("<I", len(fn.code))
        for ins in fn.code:
            buf += struct.pack("<BqhB", int(ins.op), ins.arg0, ins.arg1, len(ins.region_map))
            for r in ins.region_map:
                buf += struct.pack("<B", r)

    return bytes(buf)


def deserialize_module(data: bytes) -> Module:
    if data[:4] != MAGIC:
        raise ValueError("Invalid GVM v2 binary magic header")
    pos = 4
    n_structs, n_unions, n_strings, n_funcs, entry = struct.unpack_from("<HHHHH", data, pos)
    pos += 10

    structs: list[StructDef] = []
    for _ in range(n_structs):
        name, pos = _unpack_str(data, pos)
        (n_fields,) = struct.unpack_from("<H", data, pos)
        pos += 2
        fields: list[FieldDef] = []
        for _ in range(n_fields):
            fname, pos = _unpack_str(data, pos)
            vt, pos = _unpack_vtype(data, pos)
            fields.append(FieldDef(fname, vt))
        structs.append(StructDef(name, fields))
    for st in structs:
        st.compute_layout(structs)

    unions: list[UnionDef] = []
    for _ in range(n_unions):
        name, pos = _unpack_str(data, pos)
        (n_impls,) = struct.unpack_from("<H", data, pos)
        pos += 2
        impls: list[int] = []
        for _ in range(n_impls):
            (si,) = struct.unpack_from("<H", data, pos)
            pos += 2
            impls.append(si)
        u = UnionDef(name, impls)
        u.compute_layout(structs)
        unions.append(u)

    string_pool: list[str] = []
    for _ in range(n_strings):
        s, pos = _unpack_str(data, pos)
        string_pool.append(s)

    functions: list[FunctionDef] = []
    for _ in range(n_funcs):
        name, pos = _unpack_str(data, pos)
        num_regions, n_params, n_rets, n_locals = struct.unpack_from("<BHHH", data, pos)
        pos += 7
        param_types: list[ValueType] = []
        for _ in range(n_params):
            vt, pos = _unpack_vtype(data, pos)
            param_types.append(vt)
        ret_types: list[ValueType] = []
        for _ in range(n_rets):
            vt, pos = _unpack_vtype(data, pos)
            ret_types.append(vt)
        local_types: list[ValueType] = []
        for _ in range(n_locals):
            vt, pos = _unpack_vtype(data, pos)
            local_types.append(vt)
        (n_code,) = struct.unpack_from("<I", data, pos)
        pos += 4
        code: list[Instruction] = []
        for _ in range(n_code):
            op_val, arg0, arg1, rmap_len = struct.unpack_from("<BqhB", data, pos)
            pos += 12
            rmap = tuple(data[pos + i] for i in range(rmap_len))
            pos += rmap_len
            code.append(Instruction(Op(op_val), arg0, arg1, rmap))
        functions.append(FunctionDef(name, num_regions, param_types, ret_types, local_types, code))

    return Module(
        structs=structs,
        unions=unions,
        string_pool=string_pool,
        functions=functions,
        entry_func=entry,
    )
