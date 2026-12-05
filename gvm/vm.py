"""Zero-GC GVM v0.2 bytecode interpreter backed by OS mmap Data Stacks."""

from __future__ import annotations

from dataclasses import dataclass, field
import mmap
import struct
from typing import Optional

from .bytecode import (
    Module,
    NUM_DATA_STACKS,
    Op,
    SLOT_SIZE,
    STATIC_STACK_ID,
    bits_to_f64,
    f64_to_bits,
)
from .verifier import verify_module


DEFAULT_STACK_BYTES = 16 * 1024 * 1024  # 16 MiB virtual reservation per Data Stack
MAP_HEADER_SIZE = 16                    # [cap: u64][count: u64]
MAP_SLOT_SIZE = 24                      # [state: u64][key: i64][val: i64]


class VMRuntimeError(Exception):
    """Raised on runtime traps (out-of-bounds index, division by zero, stack/map overflow)."""


@dataclass
class VMStats:
    instructions_executed: int = 0
    bump_allocs: int = 0
    resets: int = 0
    peak_bytes: list[int] = field(default_factory=lambda: [0] * NUM_DATA_STACKS)
    final_bytes: list[int] = field(default_factory=lambda: [0] * NUM_DATA_STACKS)
    gc_pauses: int = 0
    heap_allocs: int = 0


class DataStack:
    """A single virtual-memory-backed bump-allocated Goose Data Stack."""

    def __init__(self, stack_id: int, size_bytes: int = DEFAULT_STACK_BYTES) -> None:
        self.stack_id = stack_id
        self.capacity = size_bytes
        self.mem = mmap.mmap(-1, size_bytes)
        self.sp: int = 0
        self.peak: int = 0
        self.marks: list[int] = []
        self.open_vec: Optional[list[int]] = None  # [header_offset, elem_size, count]

    def bump(self, nbytes: int) -> int:
        # Align to 8 bytes
        aligned = (nbytes + 7) & ~7
        if self.sp + aligned > self.capacity:
            raise VMRuntimeError(f"DataStack S{self.stack_id} overflow ({self.sp + aligned} > {self.capacity})")
        off = self.sp
        self.sp += aligned
        if self.sp > self.peak:
            self.peak = self.sp
        return off

    def mark(self) -> None:
        self.marks.append(self.sp)

    def reset(self) -> None:
        self.sp = self.marks.pop()

    def close(self) -> None:
        self.mem.close()


def _pack_ref(stack_id: int, offset: int) -> int:
    return (stack_id << 56) | offset


def _unpack_ref(ref: int) -> tuple[int, int]:
    return (ref >> 56) & 0xFF, ref & ((1 << 56) - 1)


def _map_hash(key: int, cap: int) -> int:
    return ((key * 11400714819323198485) & 0xFFFFFFFFFFFFFFFF) & (cap - 1)


@dataclass
class CallFrame:
    func_idx: int
    pc: int
    locals: list[int]
    region_map: tuple[int, ...]


class GVM:
    """Zero-GC Goose-Model Virtual Machine (v0.2)."""

    def __init__(self, num_stacks: int = NUM_DATA_STACKS, stack_bytes: int = DEFAULT_STACK_BYTES) -> None:
        self.num_stacks = num_stacks
        self.stack_bytes = stack_bytes

    def run(
        self,
        module: Module,
        args: Optional[list[int]] = None,
        verify: bool = True,
    ) -> tuple[Optional[int], list[str], VMStats]:
        if verify:
            verify_module(module)

        stacks = [DataStack(i, self.stack_bytes) for i in range(self.num_stacks)]
        stats = VMStats(
            peak_bytes=[0] * self.num_stacks,
            final_bytes=[0] * self.num_stacks,
        )
        output: list[str] = []

        # Build static read-only segment for string literals
        static_buf = bytearray()
        static_str_offsets: list[int] = []
        for s in module.string_pool:
            b = s.encode("utf-8")
            static_str_offsets.append(len(static_buf))
            static_buf += struct.pack("<Q", len(b))
            static_buf += b
            pad = (8 - (len(b) % 8)) % 8
            if pad:
                static_buf += b"\x00" * pad

        def read_str_bytes(sid: int, off: int) -> bytes:
            mem = static_buf if sid == STATIC_STACK_ID else stacks[sid].mem
            (slen,) = struct.unpack_from("<Q", mem, off)
            return bytes(mem[off + SLOT_SIZE:off + SLOT_SIZE + slen])

        try:
            entry_fn = module.functions[module.entry_func]
            if entry_fn.num_regions > self.num_stacks:
                raise VMRuntimeError(
                    f"Entry function requires {entry_fn.num_regions} regions, VM has {self.num_stacks}"
                )
            init_locals = [0] * len(entry_fn.local_types)
            if args:
                for i, v in enumerate(args):
                    init_locals[i] = v

            frames: list[CallFrame] = [
                CallFrame(
                    func_idx=module.entry_func,
                    pc=0,
                    locals=init_locals,
                    region_map=tuple(range(entry_fn.num_regions)),
                )
            ]
            op_stack: list[int] = []
            ret_val: Optional[int] = None

            while frames:
                frame = frames[-1]
                fn = module.functions[frame.func_idx]
                ins = fn.code[frame.pc]
                frame.pc += 1
                stats.instructions_executed += 1
                op = ins.op

                if op == Op.PUSH_I64:
                    op_stack.append(ins.arg0)
                elif op == Op.PUSH_F64:
                    op_stack.append(ins.arg0)
                elif op == Op.PUSH_BOOL:
                    op_stack.append(1 if ins.arg0 else 0)
                elif op == Op.LOAD_LOCAL:
                    op_stack.append(frame.locals[ins.arg0])
                elif op == Op.STORE_LOCAL:
                    frame.locals[ins.arg0] = op_stack.pop()
                elif op == Op.POP:
                    op_stack.pop()
                elif op == Op.DUP:
                    op_stack.append(op_stack[-1])

                # Integer ops
                elif op == Op.ADD:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(a + b)
                elif op == Op.SUB:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(a - b)
                elif op == Op.MUL:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(a * b)
                elif op == Op.DIV:
                    b, a = op_stack.pop(), op_stack.pop()
                    if b == 0:
                        raise VMRuntimeError("Division by zero")
                    op_stack.append(int(a / b))
                elif op == Op.MOD:
                    b, a = op_stack.pop(), op_stack.pop()
                    if b == 0:
                        raise VMRuntimeError("Modulo by zero")
                    q = int(a / b)
                    op_stack.append(a - q * b)
                elif op == Op.NEG:
                    op_stack.append(-op_stack.pop())
                elif op == Op.EQ:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(1 if a == b else 0)
                elif op == Op.NEQ:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(1 if a != b else 0)
                elif op == Op.LT:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(1 if a < b else 0)
                elif op == Op.LE:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(1 if a <= b else 0)
                elif op == Op.GT:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(1 if a > b else 0)
                elif op == Op.GE:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(1 if a >= b else 0)
                elif op == Op.NOT:
                    op_stack.append(0 if op_stack.pop() else 1)
                elif op == Op.AND:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(1 if (a and b) else 0)
                elif op == Op.OR:
                    b, a = op_stack.pop(), op_stack.pop()
                    op_stack.append(1 if (a or b) else 0)

                # Float64 ops
                elif op == Op.FADD:
                    b, a = bits_to_f64(op_stack.pop()), bits_to_f64(op_stack.pop())
                    op_stack.append(f64_to_bits(a + b))
                elif op == Op.FSUB:
                    b, a = bits_to_f64(op_stack.pop()), bits_to_f64(op_stack.pop())
                    op_stack.append(f64_to_bits(a - b))
                elif op == Op.FMUL:
                    b, a = bits_to_f64(op_stack.pop()), bits_to_f64(op_stack.pop())
                    op_stack.append(f64_to_bits(a * b))
                elif op == Op.FDIV:
                    b, a = bits_to_f64(op_stack.pop()), bits_to_f64(op_stack.pop())
                    if b == 0.0:
                        raise VMRuntimeError("Float division by zero")
                    op_stack.append(f64_to_bits(a / b))
                elif op == Op.FNEG:
                    op_stack.append(f64_to_bits(-bits_to_f64(op_stack.pop())))
                elif op == Op.FEQ:
                    b, a = bits_to_f64(op_stack.pop()), bits_to_f64(op_stack.pop())
                    op_stack.append(1 if a == b else 0)
                elif op == Op.FNEQ:
                    b, a = bits_to_f64(op_stack.pop()), bits_to_f64(op_stack.pop())
                    op_stack.append(1 if a != b else 0)
                elif op == Op.FLT:
                    b, a = bits_to_f64(op_stack.pop()), bits_to_f64(op_stack.pop())
                    op_stack.append(1 if a < b else 0)
                elif op == Op.FLE:
                    b, a = bits_to_f64(op_stack.pop()), bits_to_f64(op_stack.pop())
                    op_stack.append(1 if a <= b else 0)
                elif op == Op.FGT:
                    b, a = bits_to_f64(op_stack.pop()), bits_to_f64(op_stack.pop())
                    op_stack.append(1 if a > b else 0)
                elif op == Op.FGE:
                    b, a = bits_to_f64(op_stack.pop()), bits_to_f64(op_stack.pop())
                    op_stack.append(1 if a >= b else 0)
                elif op == Op.I64_TO_F64:
                    op_stack.append(f64_to_bits(float(op_stack.pop())))
                elif op == Op.F64_TO_I64:
                    op_stack.append(int(bits_to_f64(op_stack.pop())))

                # Control flow
                elif op == Op.JMP:
                    frame.pc = ins.arg0
                elif op == Op.JMP_IF_FALSE:
                    if not op_stack.pop():
                        frame.pc = ins.arg0

                # Regions
                elif op == Op.MARK:
                    stacks[frame.region_map[ins.arg0]].mark()
                elif op == Op.RESET:
                    stacks[frame.region_map[ins.arg0]].reset()
                    stats.resets += 1

                # Structs & nested inline structs
                elif op == Op.ALLOC_STRUCT:
                    sid = frame.region_map[ins.arg0]
                    st_def = module.structs[ins.arg1]
                    ds = stacks[sid]
                    off = ds.bump(st_def.byte_size)
                    ds.mem[off:off + st_def.byte_size] = b"\x00" * st_def.byte_size
                    stats.bump_allocs += 1
                    op_stack.append(_pack_ref(sid, off))

                elif op == Op.GET_FIELD:
                    ref = op_stack.pop()
                    sid, off = _unpack_ref(ref)
                    (val,) = struct.unpack_from("<q", stacks[sid].mem, off + ins.arg1)
                    op_stack.append(val)

                elif op == Op.SET_FIELD:
                    val = op_stack.pop()
                    ref = op_stack.pop()
                    sid, off = _unpack_ref(ref)
                    struct.pack_into("<q", stacks[sid].mem, off + ins.arg1, val)

                elif op == Op.GET_SUBSTRUCT_REF:
                    ref = op_stack.pop()
                    sid, off = _unpack_ref(ref)
                    op_stack.append(_pack_ref(sid, off + ins.arg1))

                elif op == Op.COPY_STRUCT:
                    src_ref = op_stack.pop()
                    dst_ref = op_stack.pop()
                    src_sid, src_off = _unpack_ref(src_ref)
                    dst_sid, dst_off = _unpack_ref(dst_ref)
                    sz = module.structs[ins.arg0].byte_size
                    stacks[dst_sid].mem[dst_off:dst_off + sz] = stacks[src_sid].mem[src_off:src_off + sz]

                # Vectors
                elif op in (Op.VEC_OPEN_I64, Op.VEC_OPEN_F64):
                    sid = frame.region_map[ins.arg0]
                    ds = stacks[sid]
                    hdr_off = ds.bump(SLOT_SIZE)
                    struct.pack_into("<Q", ds.mem, hdr_off, 0)
                    ds.open_vec = [hdr_off, SLOT_SIZE, 0]
                    stats.bump_allocs += 1
                    op_stack.append(_pack_ref(sid, hdr_off))

                elif op == Op.VEC_OPEN_STRUCT:
                    sid = frame.region_map[ins.arg0]
                    st_def = module.structs[ins.arg1]
                    ds = stacks[sid]
                    hdr_off = ds.bump(SLOT_SIZE)
                    struct.pack_into("<Q", ds.mem, hdr_off, 0)
                    ds.open_vec = [hdr_off, st_def.byte_size, 0]
                    stats.bump_allocs += 1
                    op_stack.append(_pack_ref(sid, hdr_off))

                elif op in (Op.VEC_PUSH_I64, Op.VEC_PUSH_F64):
                    val = op_stack.pop()
                    sid = frame.region_map[ins.arg0]
                    ds = stacks[sid]
                    off = ds.bump(SLOT_SIZE)
                    struct.pack_into("<q", ds.mem, off, val)
                    ds.open_vec[2] += 1  # type: ignore[index]
                    struct.pack_into("<Q", ds.mem, ds.open_vec[0], ds.open_vec[2])  # type: ignore[index]
                    stats.bump_allocs += 1

                elif op == Op.VEC_PUSH_STRUCT:
                    src_ref = op_stack.pop()
                    src_sid, src_off = _unpack_ref(src_ref)
                    sid = frame.region_map[ins.arg0]
                    st_size = module.structs[ins.arg1].byte_size
                    ds = stacks[sid]
                    dst_off = ds.bump(st_size)
                    ds.mem[dst_off:dst_off + st_size] = stacks[src_sid].mem[src_off:src_off + st_size]
                    ds.open_vec[2] += 1  # type: ignore[index]
                    struct.pack_into("<Q", ds.mem, ds.open_vec[0], ds.open_vec[2])  # type: ignore[index]
                    stats.bump_allocs += 1

                elif op == Op.VEC_CLOSE:
                    sid = frame.region_map[ins.arg0]
                    ds = stacks[sid]
                    ds.open_vec = None

                elif op == Op.VEC_LEN:
                    sid, off = _unpack_ref(op_stack.pop())
                    (length,) = struct.unpack_from("<Q", stacks[sid].mem, off)
                    op_stack.append(length)

                elif op in (Op.VEC_GET_I64, Op.VEC_GET_F64):
                    idx = op_stack.pop()
                    sid, off = _unpack_ref(op_stack.pop())
                    ds = stacks[sid]
                    (length,) = struct.unpack_from("<Q", ds.mem, off)
                    if idx < 0 or idx >= length:
                        raise VMRuntimeError(f"Index out of bounds: {idx} (len={length})")
                    (val,) = struct.unpack_from("<q", ds.mem, off + SLOT_SIZE + idx * SLOT_SIZE)
                    op_stack.append(val)

                elif op in (Op.VEC_SET_I64, Op.VEC_SET_F64):
                    val = op_stack.pop()
                    idx = op_stack.pop()
                    sid, off = _unpack_ref(op_stack.pop())
                    ds = stacks[sid]
                    (length,) = struct.unpack_from("<Q", ds.mem, off)
                    if idx < 0 or idx >= length:
                        raise VMRuntimeError(f"Index out of bounds: {idx} (len={length})")
                    struct.pack_into("<q", ds.mem, off + SLOT_SIZE + idx * SLOT_SIZE, val)

                elif op == Op.VEC_GET_ELEM_REF:
                    idx = op_stack.pop()
                    sid, off = _unpack_ref(op_stack.pop())
                    ds = stacks[sid]
                    (length,) = struct.unpack_from("<Q", ds.mem, off)
                    if idx < 0 or idx >= length:
                        raise VMRuntimeError(f"Index out of bounds: {idx} (len={length})")
                    elem_size = module.structs[ins.arg0].byte_size
                    op_stack.append(_pack_ref(sid, off + SLOT_SIZE + idx * elem_size))

                # Strings
                elif op == Op.PUSH_STR_LIT:
                    op_stack.append(_pack_ref(STATIC_STACK_ID, static_str_offsets[ins.arg0]))

                elif op == Op.STR_CONCAT:
                    b_sid, b_off = _unpack_ref(op_stack.pop())
                    a_sid, a_off = _unpack_ref(op_stack.pop())
                    combined = read_str_bytes(a_sid, a_off) + read_str_bytes(b_sid, b_off)
                    sid = frame.region_map[ins.arg0]
                    ds = stacks[sid]
                    dst_off = ds.bump(SLOT_SIZE + len(combined))
                    struct.pack_into("<Q", ds.mem, dst_off, len(combined))
                    ds.mem[dst_off + SLOT_SIZE:dst_off + SLOT_SIZE + len(combined)] = combined
                    stats.bump_allocs += 1
                    op_stack.append(_pack_ref(sid, dst_off))

                elif op == Op.STR_LEN:
                    sid, off = _unpack_ref(op_stack.pop())
                    mem = static_buf if sid == STATIC_STACK_ID else stacks[sid].mem
                    (slen,) = struct.unpack_from("<Q", mem, off)
                    op_stack.append(slen)

                elif op == Op.STR_EQ:
                    b_sid, b_off = _unpack_ref(op_stack.pop())
                    a_sid, a_off = _unpack_ref(op_stack.pop())
                    op_stack.append(1 if read_str_bytes(a_sid, a_off) == read_str_bytes(b_sid, b_off) else 0)

                # Flat inline hash map<i64, i64>
                elif op == Op.MAP_NEW:
                    sid = frame.region_map[ins.arg0]
                    cap = max(16, ins.arg1)
                    # Round up to power of 2
                    p = 16
                    while p < cap:
                        p <<= 1
                    cap = p
                    total_bytes = MAP_HEADER_SIZE + cap * MAP_SLOT_SIZE
                    ds = stacks[sid]
                    off = ds.bump(total_bytes)
                    ds.mem[off:off + total_bytes] = b"\x00" * total_bytes
                    struct.pack_into("<QQ", ds.mem, off, cap, 0)
                    stats.bump_allocs += 1
                    op_stack.append(_pack_ref(sid, off))

                elif op == Op.MAP_SET:
                    val = op_stack.pop()
                    key = op_stack.pop()
                    sid, off = _unpack_ref(op_stack.pop())
                    mem = stacks[sid].mem
                    cap, count = struct.unpack_from("<QQ", mem, off)
                    idx = _map_hash(key, cap)
                    first_tomb = -1
                    placed = False
                    for _ in range(cap):
                        slot_off = off + MAP_HEADER_SIZE + idx * MAP_SLOT_SIZE
                        state, skey, _sval = struct.unpack_from("<Qqq", mem, slot_off)
                        if state == 0:
                            target = first_tomb if first_tomb >= 0 else slot_off
                            struct.pack_into("<Qqq", mem, target, 1, key, val)
                            struct.pack_into("<Q", mem, off + 8, count + 1)
                            placed = True
                            break
                        if state == 1 and skey == key:
                            struct.pack_into("<q", mem, slot_off + 16, val)
                            placed = True
                            break
                        if state == 2 and first_tomb < 0:
                            first_tomb = slot_off
                        idx = (idx + 1) & (cap - 1)
                    if not placed:
                        if first_tomb >= 0:
                            struct.pack_into("<Qqq", mem, first_tomb, 1, key, val)
                            struct.pack_into("<Q", mem, off + 8, count + 1)
                        else:
                            raise VMRuntimeError(f"Inline DataStack map full (capacity={cap})")

                elif op == Op.MAP_GET:
                    key = op_stack.pop()
                    sid, off = _unpack_ref(op_stack.pop())
                    mem = stacks[sid].mem
                    (cap,) = struct.unpack_from("<Q", mem, off)
                    idx = _map_hash(key, cap)
                    found = 0
                    for _ in range(cap):
                        slot_off = off + MAP_HEADER_SIZE + idx * MAP_SLOT_SIZE
                        state, skey, sval = struct.unpack_from("<Qqq", mem, slot_off)
                        if state == 0:
                            break
                        if state == 1 and skey == key:
                            found = sval
                            break
                        idx = (idx + 1) & (cap - 1)
                    op_stack.append(found)

                elif op == Op.MAP_LEN:
                    sid, off = _unpack_ref(op_stack.pop())
                    (_cap, count) = struct.unpack_from("<QQ", stacks[sid].mem, off)
                    op_stack.append(count)

                elif op == Op.MAP_DELETE:
                    key = op_stack.pop()
                    sid, off = _unpack_ref(op_stack.pop())
                    mem = stacks[sid].mem
                    cap, count = struct.unpack_from("<QQ", mem, off)
                    idx = _map_hash(key, cap)
                    for _ in range(cap):
                        slot_off = off + MAP_HEADER_SIZE + idx * MAP_SLOT_SIZE
                        state, skey, _sval = struct.unpack_from("<Qqq", mem, slot_off)
                        if state == 0:
                            break
                        if state == 1 and skey == key:
                            struct.pack_into("<Q", mem, slot_off, 2)  # tombstone
                            struct.pack_into("<Q", mem, off + 8, count - 1)
                            break
                        idx = (idx + 1) & (cap - 1)

                # Closed interfaces (inline tagged unions)
                elif op == Op.UNION_PACK:
                    src_sid, src_off = _unpack_ref(op_stack.pop())
                    sid = frame.region_map[ins.arg0]
                    uidx, tag = ins.arg1 >> 8, ins.arg1 & 0xFF
                    udef = module.unions[uidx]
                    src_size = module.structs[udef.impl_structs[tag]].byte_size
                    ds = stacks[sid]
                    dst_off = ds.bump(udef.byte_size)
                    ds.mem[dst_off:dst_off + udef.byte_size] = b"\x00" * udef.byte_size
                    struct.pack_into("<Q", ds.mem, dst_off, tag)
                    ds.mem[dst_off + SLOT_SIZE:dst_off + SLOT_SIZE + src_size] = (
                        stacks[src_sid].mem[src_off:src_off + src_size]
                    )
                    stats.bump_allocs += 1
                    op_stack.append(_pack_ref(sid, dst_off))

                elif op == Op.UNION_TAG:
                    sid, off = _unpack_ref(op_stack.pop())
                    (tag,) = struct.unpack_from("<Q", stacks[sid].mem, off)
                    op_stack.append(tag)

                elif op == Op.UNION_UNPACK:
                    sid, off = _unpack_ref(op_stack.pop())
                    op_stack.append(_pack_ref(sid, off + SLOT_SIZE))

                # Calls & returns
                elif op == Op.INVOKE:
                    callee = module.functions[ins.arg0]
                    nparams = len(callee.param_types)
                    callee_locals = [0] * len(callee.local_types)
                    for i in range(nparams - 1, -1, -1):
                        callee_locals[i] = op_stack.pop()
                    callee_rmap = tuple(frame.region_map[r] for r in ins.region_map)
                    frames.append(
                        CallFrame(
                            func_idx=ins.arg0,
                            pc=0,
                            locals=callee_locals,
                            region_map=callee_rmap,
                        )
                    )

                elif op == Op.RET:
                    nrets = len(fn.return_types)
                    frames.pop()
                    if not frames and nrets > 0:
                        ret_val = op_stack.pop()
                        for _ in range(nrets - 1):
                            op_stack.pop()

                elif op == Op.RET_VOID:
                    frames.pop()

                # Diagnostics / I/O
                elif op == Op.PRINT_I64:
                    output.append(str(op_stack.pop()))
                elif op == Op.PRINT_F64:
                    fval = bits_to_f64(op_stack.pop())
                    output.append(f"{fval:g}")
                elif op == Op.PRINT_BOOL:
                    output.append("true" if op_stack.pop() else "false")
                elif op == Op.PRINT_STR:
                    sid, off = _unpack_ref(op_stack.pop())
                    output.append(read_str_bytes(sid, off).decode("utf-8"))
                elif op == Op.PRINT_VEC_I64:
                    sid, off = _unpack_ref(op_stack.pop())
                    ds = stacks[sid]
                    (length,) = struct.unpack_from("<Q", ds.mem, off)
                    elems = [
                        struct.unpack_from("<q", ds.mem, off + SLOT_SIZE + i * SLOT_SIZE)[0]
                        for i in range(length)
                    ]
                    output.append("[" + ", ".join(str(e) for e in elems) + "]")

                else:
                    raise VMRuntimeError(f"Unknown opcode {op}")

            for i, ds in enumerate(stacks):
                stats.peak_bytes[i] = ds.peak
                stats.final_bytes[i] = ds.sp

            return ret_val, output, stats
        finally:
            for ds in stacks:
                ds.close()
