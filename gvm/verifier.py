"""Load-time GVM v0.2 bytecode verifier enforcing Goose-model region & lifetime safety."""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass
from typing import Optional

from .bytecode import (
    FunctionDef,
    Instruction,
    Module,
    Op,
    TypeKind,
    ValueType,
)


class VerificationError(Exception):
    """Raised when GVM bytecode violates type, stack, or region-lifetime invariants."""


@dataclass(frozen=True)
class AbstractVal:
    vtype: ValueType
    mark_depth: int = 0  # For REF: mark depth of its region at creation time (0 = caller/static)


@dataclass(frozen=True)
class FrameState:
    stack: tuple[AbstractVal, ...]
    locals: tuple[Optional[AbstractVal], ...]
    mark_depths: tuple[int, ...]
    open_vecs: tuple[Optional[tuple[int, int]], ...]  # (elem_kind, struct_idx) or None


def analyze_function(module: Module, fn: FunctionDef) -> dict[int, FrameState]:
    """Verify a function and return its abstract FrameState map keyed by pc."""
    return _verify_function(module, 0, fn)


def verify_module(module: Module) -> None:
    if not module.functions:
        raise VerificationError("Module has no functions")
    if not (0 <= module.entry_func < len(module.functions)):
        raise VerificationError(f"Invalid entry function index {module.entry_func}")
    for fi, fn in enumerate(module.functions):
        _verify_function(module, fi, fn)


def _check_region(fn: FunctionDef, r: int, pc: int) -> None:
    if not (0 <= r < fn.num_regions):
        raise VerificationError(
            f"{fn.name}@{pc}: region r{r} out of bounds (num_regions={fn.num_regions})"
        )


def _types_compatible(actual: ValueType, expected: ValueType) -> bool:
    if actual == expected:
        return True
    # Static strings (region == -1) outlive all regions and can flow into any ref<r, str>
    if actual.is_ref_str() and expected.is_ref_str():
        return actual.region == -1 or expected.region == -1 or actual.region == expected.region
    # Wildcard expected region on locals
    if actual.is_ref() and expected.is_ref():
        return (
            actual.struct_idx == expected.struct_idx
            and actual.elem_kind == expected.elem_kind
            and (expected.region == -1 or actual.region == expected.region)
        )
    return False


def _merge_vtype(a: ValueType, b: ValueType) -> Optional[ValueType]:
    if a == b:
        return a
    if a.is_ref_str() and b.is_ref_str():
        # If one is static (-1) and one is r, merged region is r (the narrower lifetime)
        if a.region == -1:
            return b
        if b.region == -1:
            return a
    return None


def _merge_states(fn_name: str, pc: int, a: FrameState, b: FrameState) -> Optional[FrameState]:
    if a.mark_depths != b.mark_depths:
        raise VerificationError(
            f"{fn_name}@{pc}: mismatched MARK depths at join point: {a.mark_depths} vs {b.mark_depths}"
        )
    if a.open_vecs != b.open_vecs:
        raise VerificationError(
            f"{fn_name}@{pc}: mismatched open VEC states at join point: {a.open_vecs} vs {b.open_vecs}"
        )
    if len(a.stack) != len(b.stack):
        raise VerificationError(
            f"{fn_name}@{pc}: mismatched operand stack heights at join: {len(a.stack)} vs {len(b.stack)}"
        )

    new_stack: list[AbstractVal] = []
    for va, vb in zip(a.stack, b.stack):
        mt = _merge_vtype(va.vtype, vb.vtype)
        if mt is None:
            raise VerificationError(
                f"{fn_name}@{pc}: mismatched operand stack types at join: {va.vtype} vs {vb.vtype}"
            )
        new_stack.append(AbstractVal(mt, max(va.mark_depth, vb.mark_depth)))

    new_locals: list[Optional[AbstractVal]] = []
    for la, lb in zip(a.locals, b.locals):
        if la is None or lb is None:
            new_locals.append(None)
        else:
            mt = _merge_vtype(la.vtype, lb.vtype)
            if mt is None:
                new_locals.append(None)
            else:
                new_locals.append(AbstractVal(mt, max(la.mark_depth, lb.mark_depth)))

    merged = FrameState(tuple(new_stack), tuple(new_locals), a.mark_depths, a.open_vecs)
    return None if merged == a else merged


def _verify_function(module: Module, fi: int, fn: FunctionDef) -> dict[int, FrameState]:
    if not fn.code:
        raise VerificationError(f"{fn.name}: empty function body")
    if len(fn.local_types) < len(fn.param_types):
        raise VerificationError(f"{fn.name}: fewer local slots than parameters")

    init_locals: list[Optional[AbstractVal]] = [None] * len(fn.local_types)
    for i, pt in enumerate(fn.param_types):
        if pt.is_ref() and pt.region >= 0:
            _check_region(fn, pt.region, 0)
        init_locals[i] = AbstractVal(pt, mark_depth=0)

    start_state = FrameState(
        stack=(),
        locals=tuple(init_locals),
        mark_depths=(0,) * fn.num_regions,
        open_vecs=(None,) * fn.num_regions,
    )

    states: dict[int, FrameState] = {0: start_state}
    worklist: deque[int] = deque([0])

    while worklist:
        pc = worklist.popleft()
        st = states[pc]
        ins = fn.code[pc]
        next_targets = _step(module, fn, pc, ins, st)
        for tgt_pc, next_st in next_targets:
            if not (0 <= tgt_pc < len(fn.code)):
                raise VerificationError(f"{fn.name}@{pc}: jump target {tgt_pc} out of bounds")
            if tgt_pc not in states:
                states[tgt_pc] = next_st
                worklist.append(tgt_pc)
            else:
                merged = _merge_states(fn.name, tgt_pc, states[tgt_pc], next_st)
                if merged is not None:
                    states[tgt_pc] = merged
                    worklist.append(tgt_pc)
    return states


def _pop(stack: list[AbstractVal], fn_name: str, pc: int) -> AbstractVal:
    if not stack:
        raise VerificationError(f"{fn_name}@{pc}: operand stack underflow")
    return stack.pop()


def _expect(val: AbstractVal, kind: TypeKind, fn_name: str, pc: int) -> None:
    if val.vtype.kind != kind:
        raise VerificationError(f"{fn_name}@{pc}: expected {kind.name}, got {val.vtype}")


def _step(
    module: Module,
    fn: FunctionDef,
    pc: int,
    ins: Instruction,
    st: FrameState,
) -> list[tuple[int, FrameState]]:
    stack = list(st.stack)
    locs = list(st.locals)
    marks = list(st.mark_depths)
    vecs = list(st.open_vecs)
    op = ins.op

    def make_state() -> FrameState:
        return FrameState(tuple(stack), tuple(locs), tuple(marks), tuple(vecs))

    if op == Op.PUSH_I64:
        stack.append(AbstractVal(ValueType.i64()))
    elif op == Op.PUSH_F64:
        stack.append(AbstractVal(ValueType.f64()))
    elif op == Op.PUSH_BOOL:
        stack.append(AbstractVal(ValueType.boolean()))
    elif op == Op.POP:
        _pop(stack, fn.name, pc)
    elif op == Op.DUP:
        v = _pop(stack, fn.name, pc)
        stack.append(v)
        stack.append(v)
    elif op == Op.LOAD_LOCAL:
        idx = ins.arg0
        if not (0 <= idx < len(locs)):
            raise VerificationError(f"{fn.name}@{pc}: invalid local index {idx}")
        val = locs[idx]
        if val is None:
            raise VerificationError(
                f"{fn.name}@{pc}: load of uninitialized or invalidated (post-RESET) local {idx}"
            )
        stack.append(val)
    elif op == Op.STORE_LOCAL:
        idx = ins.arg0
        if not (0 <= idx < len(locs)):
            raise VerificationError(f"{fn.name}@{pc}: invalid local index {idx}")
        val = _pop(stack, fn.name, pc)
        expected = fn.local_types[idx]
        if not _types_compatible(val.vtype, expected):
            raise VerificationError(
                f"{fn.name}@{pc}: local {idx} type mismatch: expected {expected}, got {val.vtype}"
            )
        locs[idx] = val

    # Integer arithmetic & comparisons
    elif op in (Op.ADD, Op.SUB, Op.MUL, Op.DIV, Op.MOD):
        b = _pop(stack, fn.name, pc)
        a = _pop(stack, fn.name, pc)
        _expect(a, TypeKind.I64, fn.name, pc)
        _expect(b, TypeKind.I64, fn.name, pc)
        stack.append(AbstractVal(ValueType.i64()))
    elif op == Op.NEG:
        a = _pop(stack, fn.name, pc)
        _expect(a, TypeKind.I64, fn.name, pc)
        stack.append(AbstractVal(ValueType.i64()))
    elif op in (Op.EQ, Op.NEQ, Op.LT, Op.LE, Op.GT, Op.GE):
        b = _pop(stack, fn.name, pc)
        a = _pop(stack, fn.name, pc)
        if op in (Op.EQ, Op.NEQ):
            if a.vtype.kind != b.vtype.kind or a.vtype.kind not in (TypeKind.I64, TypeKind.BOOL):
                raise VerificationError(f"{fn.name}@{pc}: invalid comparison between {a.vtype} and {b.vtype}")
        else:
            _expect(a, TypeKind.I64, fn.name, pc)
            _expect(b, TypeKind.I64, fn.name, pc)
        stack.append(AbstractVal(ValueType.boolean()))
    elif op == Op.NOT:
        a = _pop(stack, fn.name, pc)
        _expect(a, TypeKind.BOOL, fn.name, pc)
        stack.append(AbstractVal(ValueType.boolean()))
    elif op in (Op.AND, Op.OR):
        b = _pop(stack, fn.name, pc)
        a = _pop(stack, fn.name, pc)
        _expect(a, TypeKind.BOOL, fn.name, pc)
        _expect(b, TypeKind.BOOL, fn.name, pc)
        stack.append(AbstractVal(ValueType.boolean()))

    # Float64 arithmetic & comparisons
    elif op in (Op.FADD, Op.FSUB, Op.FMUL, Op.FDIV):
        b = _pop(stack, fn.name, pc)
        a = _pop(stack, fn.name, pc)
        _expect(a, TypeKind.F64, fn.name, pc)
        _expect(b, TypeKind.F64, fn.name, pc)
        stack.append(AbstractVal(ValueType.f64()))
    elif op == Op.FNEG:
        a = _pop(stack, fn.name, pc)
        _expect(a, TypeKind.F64, fn.name, pc)
        stack.append(AbstractVal(ValueType.f64()))
    elif op in (Op.FEQ, Op.FNEQ, Op.FLT, Op.FLE, Op.FGT, Op.FGE):
        b = _pop(stack, fn.name, pc)
        a = _pop(stack, fn.name, pc)
        _expect(a, TypeKind.F64, fn.name, pc)
        _expect(b, TypeKind.F64, fn.name, pc)
        stack.append(AbstractVal(ValueType.boolean()))
    elif op == Op.I64_TO_F64:
        a = _pop(stack, fn.name, pc)
        _expect(a, TypeKind.I64, fn.name, pc)
        stack.append(AbstractVal(ValueType.f64()))
    elif op == Op.F64_TO_I64:
        a = _pop(stack, fn.name, pc)
        _expect(a, TypeKind.F64, fn.name, pc)
        stack.append(AbstractVal(ValueType.i64()))

    # Control flow
    elif op == Op.JMP:
        return [(ins.arg0, make_state())]
    elif op == Op.JMP_IF_FALSE:
        cond = _pop(stack, fn.name, pc)
        _expect(cond, TypeKind.BOOL, fn.name, pc)
        s = make_state()
        return [(pc + 1, s), (ins.arg0, s)]

    # Regions & MARK/RESET
    elif op == Op.MARK:
        r = ins.arg0
        _check_region(fn, r, pc)
        if vecs[r] is not None:
            raise VerificationError(f"{fn.name}@{pc}: cannot MARK r{r} while a vec is open on r{r}")
        marks[r] += 1

    elif op == Op.RESET:
        r = ins.arg0
        _check_region(fn, r, pc)
        if marks[r] <= 0:
            raise VerificationError(f"{fn.name}@{pc}: RESET r{r} without matching MARK")
        if vecs[r] is not None:
            raise VerificationError(f"{fn.name}@{pc}: cannot RESET r{r} while a vec is open on r{r}")
        marks[r] -= 1
        new_depth = marks[r]
        for sv in stack:
            if sv.vtype.is_ref() and sv.vtype.region == r and sv.mark_depth > new_depth:
                raise VerificationError(
                    f"{fn.name}@{pc}: RESET r{r} invalidates live reference {sv.vtype} on operand stack"
                )
        for i, lv in enumerate(locs):
            if lv is not None and lv.vtype.is_ref() and lv.vtype.region == r and lv.mark_depth > new_depth:
                locs[i] = None

    # Structs & nested inline structs
    elif op == Op.ALLOC_STRUCT:
        r, sidx = ins.arg0, ins.arg1
        _check_region(fn, r, pc)
        if not (0 <= sidx < len(module.structs)):
            raise VerificationError(f"{fn.name}@{pc}: invalid struct index {sidx}")
        if vecs[r] is not None:
            raise VerificationError(f"{fn.name}@{pc}: cannot ALLOC_STRUCT on r{r} while a vec is open")
        stack.append(AbstractVal(ValueType.ref_struct(r, sidx), mark_depth=marks[r]))

    elif op == Op.GET_FIELD:
        ref = _pop(stack, fn.name, pc)
        if not ref.vtype.is_ref_struct():
            raise VerificationError(f"{fn.name}@{pc}: GET_FIELD requires struct ref, got {ref.vtype}")
        st_def = module.structs[ref.vtype.struct_idx]
        if not (0 <= ins.arg0 < len(st_def.fields)):
            raise VerificationError(f"{fn.name}@{pc}: invalid field index {ins.arg0} on {st_def.name}")
        ftype = st_def.fields[ins.arg0].vtype
        if ftype.kind == TypeKind.STRUCT:
            raise VerificationError(f"{fn.name}@{pc}: use GET_SUBSTRUCT_REF for nested struct field")
        stack.append(AbstractVal(ftype, mark_depth=ref.mark_depth if ftype.is_ref() else 0))

    elif op == Op.SET_FIELD:
        val = _pop(stack, fn.name, pc)
        ref = _pop(stack, fn.name, pc)
        if not ref.vtype.is_ref_struct():
            raise VerificationError(f"{fn.name}@{pc}: SET_FIELD requires struct ref, got {ref.vtype}")
        st_def = module.structs[ref.vtype.struct_idx]
        if not (0 <= ins.arg0 < len(st_def.fields)):
            raise VerificationError(f"{fn.name}@{pc}: invalid field index {ins.arg0} on {st_def.name}")
        ftype = st_def.fields[ins.arg0].vtype
        if not _types_compatible(val.vtype, ftype):
            raise VerificationError(
                f"{fn.name}@{pc}: SET_FIELD type mismatch on {st_def.name}.{st_def.fields[ins.arg0].name}: "
                f"expected {ftype}, got {val.vtype}"
            )
        if val.vtype.is_ref() and val.vtype.region >= 0 and val.mark_depth > ref.mark_depth:
            raise VerificationError(
                f"{fn.name}@{pc}: lifetime outlives violation: storing ref (mark_depth={val.mark_depth}) "
                f"into longer-lived struct (mark_depth={ref.mark_depth})"
            )

    elif op == Op.GET_SUBSTRUCT_REF:
        ref = _pop(stack, fn.name, pc)
        if not ref.vtype.is_ref_struct():
            raise VerificationError(f"{fn.name}@{pc}: GET_SUBSTRUCT_REF requires struct ref")
        st_def = module.structs[ref.vtype.struct_idx]
        if not (0 <= ins.arg0 < len(st_def.fields)):
            raise VerificationError(f"{fn.name}@{pc}: invalid field index {ins.arg0}")
        ftype = st_def.fields[ins.arg0].vtype
        if ftype.kind != TypeKind.STRUCT:
            raise VerificationError(f"{fn.name}@{pc}: field {ins.arg0} is not a nested inline struct")
        # Sub-struct lives inline at offset inside parent -> inherits parent's region and mark_depth!
        stack.append(AbstractVal(ValueType.ref_struct(ref.vtype.region, ftype.struct_idx), mark_depth=ref.mark_depth))

    elif op == Op.COPY_STRUCT:
        sidx = ins.arg0
        src = _pop(stack, fn.name, pc)
        dst = _pop(stack, fn.name, pc)
        if not (src.vtype.is_ref_struct() and src.vtype.struct_idx == sidx):
            raise VerificationError(f"{fn.name}@{pc}: COPY_STRUCT src mismatch")
        if not (dst.vtype.is_ref_struct() and dst.vtype.struct_idx == sidx):
            raise VerificationError(f"{fn.name}@{pc}: COPY_STRUCT dst mismatch")

    # Vectors
    elif op == Op.VEC_OPEN_I64:
        r = ins.arg0
        _check_region(fn, r, pc)
        if vecs[r] is not None:
            raise VerificationError(f"{fn.name}@{pc}: VEC_OPEN on r{r} while another vec is already open")
        vecs[r] = (int(TypeKind.I64), -1)
        stack.append(AbstractVal(ValueType.ref_vec_i64(r), mark_depth=marks[r]))

    elif op == Op.VEC_OPEN_F64:
        r = ins.arg0
        _check_region(fn, r, pc)
        if vecs[r] is not None:
            raise VerificationError(f"{fn.name}@{pc}: VEC_OPEN on r{r} while another vec is already open")
        vecs[r] = (int(TypeKind.F64), -1)
        stack.append(AbstractVal(ValueType.ref_vec_f64(r), mark_depth=marks[r]))

    elif op == Op.VEC_OPEN_STRUCT:
        r, sidx = ins.arg0, ins.arg1
        _check_region(fn, r, pc)
        if not (0 <= sidx < len(module.structs)):
            raise VerificationError(f"{fn.name}@{pc}: invalid struct index {sidx}")
        if vecs[r] is not None:
            raise VerificationError(f"{fn.name}@{pc}: VEC_OPEN on r{r} while another vec is already open")
        vecs[r] = (int(TypeKind.STRUCT), sidx)
        stack.append(AbstractVal(ValueType.ref_vec_struct(r, sidx), mark_depth=marks[r]))

    elif op == Op.VEC_PUSH_I64:
        r = ins.arg0
        _check_region(fn, r, pc)
        if vecs[r] != (int(TypeKind.I64), -1):
            raise VerificationError(f"{fn.name}@{pc}: VEC_PUSH_I64 on r{r} without open vec<i64>")
        val = _pop(stack, fn.name, pc)
        _expect(val, TypeKind.I64, fn.name, pc)

    elif op == Op.VEC_PUSH_F64:
        r = ins.arg0
        _check_region(fn, r, pc)
        if vecs[r] != (int(TypeKind.F64), -1):
            raise VerificationError(f"{fn.name}@{pc}: VEC_PUSH_F64 on r{r} without open vec<f64>")
        val = _pop(stack, fn.name, pc)
        _expect(val, TypeKind.F64, fn.name, pc)

    elif op == Op.VEC_PUSH_STRUCT:
        r, sidx = ins.arg0, ins.arg1
        _check_region(fn, r, pc)
        if vecs[r] != (int(TypeKind.STRUCT), sidx):
            raise VerificationError(f"{fn.name}@{pc}: VEC_PUSH_STRUCT on r{r} without matching open vec")
        val = _pop(stack, fn.name, pc)
        if not val.vtype.is_ref_struct() or val.vtype.struct_idx != sidx:
            raise VerificationError(f"{fn.name}@{pc}: VEC_PUSH_STRUCT expects ref to struct#{sidx}")

    elif op == Op.VEC_CLOSE:
        r = ins.arg0
        _check_region(fn, r, pc)
        ov = vecs[r]
        if ov is None:
            raise VerificationError(f"{fn.name}@{pc}: VEC_CLOSE on r{r} with no open vec")
        vecs[r] = None

    elif op == Op.VEC_LEN:
        ref = _pop(stack, fn.name, pc)
        if not ref.vtype.is_ref_vec():
            raise VerificationError(f"{fn.name}@{pc}: VEC_LEN requires vec ref, got {ref.vtype}")
        stack.append(AbstractVal(ValueType.i64()))

    elif op == Op.VEC_GET_I64:
        idx = _pop(stack, fn.name, pc)
        ref = _pop(stack, fn.name, pc)
        _expect(idx, TypeKind.I64, fn.name, pc)
        if not (ref.vtype.is_ref() and ref.vtype.elem_kind == TypeKind.I64):
            raise VerificationError(f"{fn.name}@{pc}: VEC_GET_I64 requires ref<vec<i64>>")
        stack.append(AbstractVal(ValueType.i64()))

    elif op == Op.VEC_SET_I64:
        val = _pop(stack, fn.name, pc)
        idx = _pop(stack, fn.name, pc)
        ref = _pop(stack, fn.name, pc)
        _expect(val, TypeKind.I64, fn.name, pc)
        _expect(idx, TypeKind.I64, fn.name, pc)
        if not (ref.vtype.is_ref() and ref.vtype.elem_kind == TypeKind.I64):
            raise VerificationError(f"{fn.name}@{pc}: VEC_SET_I64 requires ref<vec<i64>>")

    elif op == Op.VEC_GET_F64:
        idx = _pop(stack, fn.name, pc)
        ref = _pop(stack, fn.name, pc)
        _expect(idx, TypeKind.I64, fn.name, pc)
        if not (ref.vtype.is_ref() and ref.vtype.elem_kind == TypeKind.F64):
            raise VerificationError(f"{fn.name}@{pc}: VEC_GET_F64 requires ref<vec<f64>>")
        stack.append(AbstractVal(ValueType.f64()))

    elif op == Op.VEC_SET_F64:
        val = _pop(stack, fn.name, pc)
        idx = _pop(stack, fn.name, pc)
        ref = _pop(stack, fn.name, pc)
        _expect(val, TypeKind.F64, fn.name, pc)
        _expect(idx, TypeKind.I64, fn.name, pc)
        if not (ref.vtype.is_ref() and ref.vtype.elem_kind == TypeKind.F64):
            raise VerificationError(f"{fn.name}@{pc}: VEC_SET_F64 requires ref<vec<f64>>")

    elif op == Op.VEC_GET_ELEM_REF:
        sidx = ins.arg0
        idx = _pop(stack, fn.name, pc)
        ref = _pop(stack, fn.name, pc)
        _expect(idx, TypeKind.I64, fn.name, pc)
        if not (ref.vtype.is_ref() and ref.vtype.elem_kind == TypeKind.VEC and ref.vtype.struct_idx == sidx):
            raise VerificationError(f"{fn.name}@{pc}: VEC_GET_ELEM_REF requires ref<vec<struct#{sidx}>>")
        stack.append(AbstractVal(ValueType.ref_struct(ref.vtype.region, sidx), mark_depth=ref.mark_depth))

    # Strings
    elif op == Op.PUSH_STR_LIT:
        if not (0 <= ins.arg0 < len(module.string_pool)):
            raise VerificationError(f"{fn.name}@{pc}: invalid string pool index {ins.arg0}")
        stack.append(AbstractVal(ValueType.ref_str(-1), mark_depth=0))

    elif op == Op.STR_CONCAT:
        r = ins.arg0
        _check_region(fn, r, pc)
        if vecs[r] is not None:
            raise VerificationError(f"{fn.name}@{pc}: cannot STR_CONCAT on r{r} while a vec is open")
        b = _pop(stack, fn.name, pc)
        a = _pop(stack, fn.name, pc)
        if not (a.vtype.is_ref_str() and b.vtype.is_ref_str()):
            raise VerificationError(f"{fn.name}@{pc}: STR_CONCAT requires two str refs")
        stack.append(AbstractVal(ValueType.ref_str(r), mark_depth=marks[r]))

    elif op == Op.STR_LEN:
        a = _pop(stack, fn.name, pc)
        if not a.vtype.is_ref_str():
            raise VerificationError(f"{fn.name}@{pc}: STR_LEN requires str ref")
        stack.append(AbstractVal(ValueType.i64()))

    elif op == Op.STR_EQ:
        b = _pop(stack, fn.name, pc)
        a = _pop(stack, fn.name, pc)
        if not (a.vtype.is_ref_str() and b.vtype.is_ref_str()):
            raise VerificationError(f"{fn.name}@{pc}: STR_EQ requires two str refs")
        stack.append(AbstractVal(ValueType.boolean()))

    # Flat inline maps
    elif op == Op.MAP_NEW:
        r = ins.arg0
        _check_region(fn, r, pc)
        if vecs[r] is not None:
            raise VerificationError(f"{fn.name}@{pc}: cannot MAP_NEW on r{r} while a vec is open")
        stack.append(AbstractVal(ValueType.ref_map_i64(r), mark_depth=marks[r]))

    elif op == Op.MAP_SET:
        val = _pop(stack, fn.name, pc)
        key = _pop(stack, fn.name, pc)
        m = _pop(stack, fn.name, pc)
        _expect(val, TypeKind.I64, fn.name, pc)
        _expect(key, TypeKind.I64, fn.name, pc)
        if not m.vtype.is_ref_map():
            raise VerificationError(f"{fn.name}@{pc}: MAP_SET requires map ref")

    elif op == Op.MAP_GET:
        key = _pop(stack, fn.name, pc)
        m = _pop(stack, fn.name, pc)
        _expect(key, TypeKind.I64, fn.name, pc)
        if not m.vtype.is_ref_map():
            raise VerificationError(f"{fn.name}@{pc}: MAP_GET requires map ref")
        stack.append(AbstractVal(ValueType.i64()))

    elif op == Op.MAP_LEN:
        m = _pop(stack, fn.name, pc)
        if not m.vtype.is_ref_map():
            raise VerificationError(f"{fn.name}@{pc}: MAP_LEN requires map ref")
        stack.append(AbstractVal(ValueType.i64()))

    elif op == Op.MAP_DELETE:
        key = _pop(stack, fn.name, pc)
        m = _pop(stack, fn.name, pc)
        _expect(key, TypeKind.I64, fn.name, pc)
        if not m.vtype.is_ref_map():
            raise VerificationError(f"{fn.name}@{pc}: MAP_DELETE requires map ref")

    # Closed interface / inline tagged unions
    elif op == Op.UNION_PACK:
        r = ins.arg0
        uidx, tag = ins.arg1 >> 8, ins.arg1 & 0xFF
        _check_region(fn, r, pc)
        if vecs[r] is not None:
            raise VerificationError(f"{fn.name}@{pc}: cannot UNION_PACK on r{r} while a vec is open")
        if not (0 <= uidx < len(module.unions)):
            raise VerificationError(f"{fn.name}@{pc}: invalid union index {uidx}")
        u = module.unions[uidx]
        if not (0 <= tag < len(u.impl_structs)):
            raise VerificationError(f"{fn.name}@{pc}: invalid tag {tag} for union {u.name}")
        expected_sidx = u.impl_structs[tag]
        val = _pop(stack, fn.name, pc)
        if not (val.vtype.is_ref_struct() and val.vtype.struct_idx == expected_sidx):
            raise VerificationError(
                f"{fn.name}@{pc}: UNION_PACK expects ref to struct#{expected_sidx}, got {val.vtype}"
            )
        stack.append(AbstractVal(ValueType.ref_union(r, uidx), mark_depth=marks[r]))

    elif op == Op.UNION_TAG:
        u = _pop(stack, fn.name, pc)
        if not u.vtype.is_ref_union():
            raise VerificationError(f"{fn.name}@{pc}: UNION_TAG requires union ref, got {u.vtype}")
        stack.append(AbstractVal(ValueType.i64()))

    elif op == Op.UNION_UNPACK:
        sidx = ins.arg0
        u = _pop(stack, fn.name, pc)
        if not u.vtype.is_ref_union():
            raise VerificationError(f"{fn.name}@{pc}: UNION_UNPACK requires union ref")
        udef = module.unions[u.vtype.struct_idx]
        if sidx not in udef.impl_structs:
            raise VerificationError(f"{fn.name}@{pc}: struct#{sidx} is not an implementor of {udef.name}")
        stack.append(AbstractVal(ValueType.ref_struct(u.vtype.region, sidx), mark_depth=u.mark_depth))

    # Calls & returns (including multiple return values)
    elif op == Op.INVOKE:
        cidx = ins.arg0
        if not (0 <= cidx < len(module.functions)):
            raise VerificationError(f"{fn.name}@{pc}: invalid INVOKE target {cidx}")
        callee = module.functions[cidx]
        if len(ins.region_map) != callee.num_regions:
            raise VerificationError(
                f"{fn.name}@{pc}: INVOKE {callee.name} expects {callee.num_regions} regions, "
                f"got {len(ins.region_map)}"
            )
        # Regions that callee allocates on cannot be bound to a caller region with an open vec
        alloc_ops = {
            Op.MARK, Op.RESET, Op.ALLOC_STRUCT, Op.VEC_OPEN_I64, Op.VEC_OPEN_F64,
            Op.VEC_OPEN_STRUCT, Op.STR_CONCAT, Op.MAP_NEW, Op.UNION_PACK,
        }
        callee_mut_regions = {cins.arg0 for cins in callee.code if cins.op in alloc_ops}
        for c_r, cr in enumerate(ins.region_map):
            _check_region(fn, cr, pc)
            if vecs[cr] is not None and c_r in callee_mut_regions:
                raise VerificationError(
                    f"{fn.name}@{pc}: cannot pass region r{cr} with open vec to {callee.name} "
                    f"which allocates on callee region r{c_r}"
                )
        args = [_pop(stack, fn.name, pc) for _ in range(len(callee.param_types))]
        args.reverse()
        for i, (arg, expected) in enumerate(zip(args, callee.param_types)):
            if expected.is_ref() and expected.region >= 0:
                remapped = expected.with_region(ins.region_map[expected.region])
            else:
                remapped = expected
            if not _types_compatible(arg.vtype, remapped):
                raise VerificationError(
                    f"{fn.name}@{pc}: INVOKE {callee.name} arg {i} mismatch: expected {remapped}, got {arg.vtype}"
                )
        for rt in callee.return_types:
            if rt.is_ref() and rt.region >= 0:
                out_r = ins.region_map[rt.region]
                stack.append(AbstractVal(rt.with_region(out_r), mark_depth=marks[out_r]))
            else:
                stack.append(AbstractVal(rt, mark_depth=0))

    # Diagnostics / I/O
    elif op == Op.PRINT_I64:
        _expect(_pop(stack, fn.name, pc), TypeKind.I64, fn.name, pc)
    elif op == Op.PRINT_F64:
        _expect(_pop(stack, fn.name, pc), TypeKind.F64, fn.name, pc)
    elif op == Op.PRINT_BOOL:
        _expect(_pop(stack, fn.name, pc), TypeKind.BOOL, fn.name, pc)
    elif op == Op.PRINT_STR:
        v = _pop(stack, fn.name, pc)
        if not v.vtype.is_ref_str():
            raise VerificationError(f"{fn.name}@{pc}: PRINT_STR requires str ref")
    elif op == Op.PRINT_VEC_I64:
        v = _pop(stack, fn.name, pc)
        if not (v.vtype.is_ref() and v.vtype.elem_kind == TypeKind.I64):
            raise VerificationError(f"{fn.name}@{pc}: PRINT_VEC_I64 requires ref<vec<i64>>")

    elif op == Op.RET:
        if any(m != 0 for m in marks):
            raise VerificationError(f"{fn.name}@{pc}: RET with unclosed MARKs: {marks}")
        if any(v is not None for v in vecs):
            raise VerificationError(f"{fn.name}@{pc}: RET with open VECs: {vecs}")
        if not fn.return_types:
            raise VerificationError(f"{fn.name}@{pc}: RET in void function (use RET_VOID)")
        vals = [_pop(stack, fn.name, pc) for _ in range(len(fn.return_types))]
        vals.reverse()
        for val, expected in zip(vals, fn.return_types):
            if not _types_compatible(val.vtype, expected):
                raise VerificationError(
                    f"{fn.name}@{pc}: RET type mismatch: expected {expected}, got {val.vtype}"
                )
            if val.vtype.is_ref() and val.vtype.region >= 0 and val.mark_depth > 0:
                raise VerificationError(
                    f"{fn.name}@{pc}: dangling return reference {val.vtype} allocated in local MARK scope"
                )
        return []

    elif op == Op.RET_VOID:
        if any(m != 0 for m in marks):
            raise VerificationError(f"{fn.name}@{pc}: RET_VOID with unclosed MARKs: {marks}")
        if any(v is not None for v in vecs):
            raise VerificationError(f"{fn.name}@{pc}: RET_VOID with open VECs: {vecs}")
        if fn.return_types:
            raise VerificationError(f"{fn.name}@{pc}: RET_VOID in non-void function")
        return []

    else:
        raise VerificationError(f"{fn.name}@{pc}: unknown opcode {op}")

    return [(pc + 1, make_state())]
