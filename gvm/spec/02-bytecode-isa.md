# 02 — GVM v0.2 Bytecode ISA & Binary Format

GVM uses a typed, stack-based bytecode instruction set where every function explicitly declares its abstract **region parameters** (`r0, r1, ...`). Concrete Data Stack bindings are passed at each `INVOKE` call site.

---

## 1. Complete Opcode Reference

Notation: `[before -> after]` shows the operand stack top on the right.

### 1.1 Constants, Locals & Stack Manipulation

| Hex | Mnemonic | Operands | Stack Effect | Description |
| :--- | :--- | :--- | :--- | :--- |
| `0x08` | `PUSH_I32` | `arg0: i32` | `[ -> i32 ]` | Push 32-bit signed integer literal |
| `0x01` | `PUSH_I64` | `arg0: i64` | `[ -> i64 ]` | Push 64-bit signed integer literal |
| `0x02` | `PUSH_F64` | `arg0: i64` | `[ -> f64 ]` | Push IEEE-754 double (bit-cast in `arg0`) |
| `0x03` | `PUSH_BOOL` | `arg0: 0\|1` | `[ -> bool ]` | Push boolean constant |
| `0x04` | `LOAD_LOCAL` | `arg0: idx` | `[ -> val ]` | Push local slot `idx` |
| `0x05` | `STORE_LOCAL` | `arg0: idx` | `[ val -> ]` | Store top-of-stack into local slot `idx` |
| `0x06` | `POP` | — | `[ val -> ]` | Discard top-of-stack value |
| `0x07` | `DUP` | — | `[ val -> val, val ]` | Duplicate top-of-stack value |

### 1.2 Integer Arithmetic & Boolean Logic

| Hex | Mnemonic | Stack Effect | Notes |
| :--- | :--- | :--- | :--- |
| `0x10` | `ADD` | `[ a, b -> a + b ]` | `i64` addition |
| `0x11` | `SUB` | `[ a, b -> a - b ]` | `i64` subtraction |
| `0x12` | `MUL` | `[ a, b -> a * b ]` | `i64` multiplication |
| `0x13` | `DIV` | `[ a, b -> a / b ]` | Truncates toward zero; traps on `b == 0` |
| `0x14` | `MOD` | `[ a, b -> a % b ]` | Java remainder semantics (truncates toward zero); traps on `b == 0` |
| `0x15` | `NEG` | `[ a -> -a ]` | `i64` negation |
| `0x16`–`0x1B` | `EQ`, `NEQ`, `LT`, `LE`, `GT`, `GE` | `[ a, b -> bool ]` | `EQ`/`NEQ` accept `i64` or `bool`; ordering ops require `i64` |
| `0x1C` | `NOT` | `[ a -> !a ]` | Boolean negation |
| `0x1D`–`0x1E` | `AND`, `OR` | `[ a, b -> bool ]` | Non-short-circuiting boolean ops (compiler emits jumps for short-circuit `&&`/`\|\|`) |
| `0x8A`–`0x8F` | `BAND`, `BOR`, `BXOR`, `SHL`, `SHR`, `USHR` | `[ a, b -> i64 ]` | 64-bit bitwise (`&`, `\|`, `^`) and shift (`<<`, `>>`, `>>>`) operations |
| `0x90`–`0x9F`, `0xA0`–`0xA6` | `I32_ADD`..`I32_GE`, `I32_TO_I64`, `I64_TO_I32`, `I32_TO_F64`, `F64_TO_I32` | `[ i32, ... -> i32\|bool\|i64\|f64 ]` | Native 32-bit `int` arithmetic, bitwise, shift, comparison (`IF_ICMPxx` fused), `IINC`-fused counted loops, and conversions (enables HotSpot C2 range-check elimination via `Integer.compareUnsigned`) |

### 1.3 Float64 Arithmetic & Conversions

| Hex | Mnemonic | Stack Effect | Notes |
| :--- | :--- | :--- | :--- |
| `0x50`–`0x53` | `FADD`, `FSUB`, `FMUL`, `FDIV` | `[ a, b -> f64 ]` | `FDIV` traps on `b == 0.0` |
| `0x54` | `FNEG` | `[ a -> -a ]` | `f64` negation |
| `0x5D`–`0x60` | `FSQRT`, `FSIN`, `FCOS`, `FABS` | `[ a -> f64 ]` | IEEE-754 `Math.sqrt`, `Math.sin`, `Math.cos`, `Math.abs` |
| `0x55`–`0x5A` | `FEQ`, `FNEQ`, `FLT`, `FLE`, `FGT`, `FGE` | `[ a, b -> bool ]` | IEEE-754 comparisons |
| `0x5B` | `I64_TO_F64` | `[ i64 -> f64 ]` | Convert `i64` to `f64` |
| `0x5C` | `F64_TO_I64` | `[ f64 -> i64 ]` | Truncate `f64` toward zero to `i64` |

### 1.4 Control Flow & Calls

| Hex | Mnemonic | Operands | Stack Effect | Description |
| :--- | :--- | :--- | :--- | :--- |
| `0x20` | `JMP` | `arg0: pc` | `[ -> ]` | Unconditional jump to instruction `pc` |
| `0x21` | `JMP_IF_FALSE` | `arg0: pc` | `[ bool -> ]` | Jump to `pc` if top is `false` (`0`) |
| `0x22` | `INVOKE` | `arg0: func_idx`, `region_map: (r0, ...)` | `[ args... -> rets... ]` | Bind callee region `i` to caller region `region_map[i]`, invoke function, push all return values in order |
| `0x23` | `RET` | — | `[ rets... -> ]` | Return `len(fn.return_types)` values to caller |
| `0x24` | `RET_VOID` | — | `[ -> ]` | Return from a void function |

### 1.5 Regions, Structs & Inline Vectors

| Hex | Mnemonic | Operands | Stack Effect | Description |
| :--- | :--- | :--- | :--- | :--- |
| `0x30` | `MARK` | `arg0: r` | `[ -> ]` | Push current bump pointer `sp` of stack `r` |
| `0x31` | `RESET` | `arg0: r` | `[ -> ]` | Restore `sp` of stack `r` to last mark ($O(1)$ bulk free) |
| `0x32` | `ALLOC_STRUCT` | `arg0: r`, `arg1: sidx` | `[ -> ref<r, S> ]` | Bump-allocate zeroed struct `sidx` on `r` |
| `0x33` | `GET_FIELD` | `arg0: fidx`, `arg1: byte_off` | `[ ref -> val ]` | Load 8-byte primitive field at `ref + byte_off` |
| `0x34` | `SET_FIELD` | `arg0: fidx`, `arg1: byte_off` | `[ ref, val -> ]` | Store 8-byte primitive field at `ref + byte_off` |
| `0x3E` | `GET_SUBSTRUCT_REF` | `arg0: fidx`, `arg1: byte_off` | `[ ref<r, P> -> ref<r, C> ]` | Return inline ref to nested struct field (zero copy) |
| `0x3F` | `COPY_STRUCT` | `arg0: sidx` | `[ dst_ref, src_ref -> ]` | Copy `sizeof(sidx)` raw bytes from `src` to `dst` |
| `0x35` | `VEC_OPEN_I64` | `arg0: r` | `[ -> ref<r, vec<i64>> ]` | Open growable `vec<i64>` at tip of `r` |
| `0x60` | `VEC_OPEN_F64` | `arg0: r` | `[ -> ref<r, vec<f64>> ]` | Open growable `vec<f64>` at tip of `r` |
| `0x36` | `VEC_OPEN_STRUCT` | `arg0: r`, `arg1: sidx` | `[ -> ref<r, vec<S>> ]` | Open growable `vec<S>` at tip of `r` |
| `0x64` | `VEC_RESUME_I64` | `arg0: r` | `[ ref<r, vec<i64>> -> ]` | Resume tip ownership of an arena-owned `vec<i64>` (traps if not at stack tip) |
| `0x65` | `VEC_RESUME_F64` | `arg0: r` | `[ ref<r, vec<f64>> -> ]` | Resume tip ownership of an arena-owned `vec<f64>` (traps if not at stack tip) |
| `0x66` | `VEC_RESUME_STRUCT` | `arg0: r`, `arg1: sidx` | `[ ref<r, vec<S>> -> ]` | Resume tip ownership of an arena-owned `vec<S>` (traps if not at stack tip) |
| `0x37` | `VEC_PUSH_I64` | `arg0: r` | `[ i64 -> ]` | Bump-append `i64` to open vec on `r`, update `len` |
| `0x61` | `VEC_PUSH_F64` | `arg0: r` | `[ f64 -> ]` | Bump-append `f64` to open vec on `r`, update `len` |
| `0x38` | `VEC_PUSH_STRUCT` | `arg0: r`, `arg1: sidx` | `[ ref<_, S> -> ]` | Copy struct bytes inline to tip of `r`, update `len` |
| `0x67` | `VEC_EMPLACE_STRUCT` | `arg0: r`, `arg1: sidx` | `[ -> ref<r, S> ]` | Reserve uninitialized struct slot directly at tip of `r`, update `len`, and return inline element ref for in-place initialization (zero copy) |
| `0x39` | `VEC_CLOSE` | `arg0: r` | `[ -> ]` | Seal active open vec on `r` |
| `0x3A` | `VEC_LEN` | — | `[ vec_ref -> i64 ]` | Read `u64` length header |
| `0x3B` | `VEC_GET_I64` | — | `[ vec_ref, idx -> i64 ]` | Bounds-checked `i64` element load |
| `0x3C` | `VEC_SET_I64` | — | `[ vec_ref, idx, val -> ]` | Bounds-checked `i64` element store |
| `0x62` | `VEC_GET_F64` | — | `[ vec_ref, idx -> f64 ]` | Bounds-checked `f64` element load |
| `0x63` | `VEC_SET_F64` | — | `[ vec_ref, idx, val -> ]` | Bounds-checked `f64` element store |
| `0x3D` | `VEC_GET_ELEM_REF` | `arg0: sidx` | `[ vec_ref, idx -> ref<r, S> ]` | Bounds-checked inline element ref (zero copy) |

### 1.6 Strings, Flat Inline Maps & Closed Interfaces

| Hex | Mnemonic | Operands | Stack Effect | Description |
| :--- | :--- | :--- | :--- | :--- |
| `0x70` | `PUSH_STR_LIT` | `arg0: pool_idx` | `[ -> ref<static, str> ]` | Push `'static` string literal ref |
| `0x71` | `STR_CONCAT` | `arg0: r` | `[ a, b -> ref<r, str> ]` | Allocate concatenated UTF-8 string on `r` |
| `0x72` | `STR_LEN` | — | `[ str_ref -> i64 ]` | Byte length of UTF-8 string |
| `0x73` | `STR_EQ` | — | `[ a, b -> bool ]` | Content equality of two strings |
| `0x78` | `MAP_NEW` | `arg0: r`, `arg1: cap` | `[ -> ref<r, map> ]` | Allocate flat inline hash map on `r` |
| `0x79` | `MAP_SET` | — | `[ map_ref, key, val -> ]` | Insert/update `key -> val` (traps if full) |
| `0x7A` | `MAP_GET` | — | `[ map_ref, key -> i64 ]` | Lookup `key` (returns `0` if absent) |
| `0x7B` | `MAP_LEN` | — | `[ map_ref -> i64 ]` | Current entry count |
| `0x7C` | `MAP_DELETE` | — | `[ map_ref, key -> ]` | Mark slot as tombstone and decrement count |
| `0x80` | `UNION_PACK` | `arg0: r`, `arg1: (uidx<<8)\|tag` | `[ ref<_, S> -> ref<r, U> ]` | Pack concrete struct into inline tagged union on `r` |
| `0x81` | `UNION_TAG` | — | `[ union_ref -> i64 ]` | Load discriminant tag |
| `0x82` | `UNION_UNPACK` | `arg0: sidx` | `[ ref<r, U> -> ref<r, S> ]` | Return inline payload ref at `offset + 8` |

### 1.7 Diagnostic Output

| Hex | Mnemonic | Stack Effect |
| :--- | :--- | :--- |
| `0x45` | `PRINT_I32` | `[ i32 -> ]` |
| `0x40` | `PRINT_I64` | `[ i64 -> ]` |
| `0x41` | `PRINT_VEC_I64` | `[ ref<_, vec<i64>> -> ]` |
| `0x42` | `PRINT_F64` | `[ f64 -> ]` |
| `0x43` | `PRINT_BOOL` | `[ bool -> ]` |
| `0x44` | `PRINT_STR` | `[ ref<_, str> -> ]` |

---

## 2. Binary `.gvm` v2 Wire Format

All multi-byte integers are **little-endian**.

```text
Header (14 bytes):
  [0..4]   magic        : b"GVM\x02"
  [4..6]   n_structs    : u16
  [6..8]   n_unions     : u16
  [8..10]  n_strings    : u16
  [10..12] n_funcs      : u16
  [12..14] entry_func   : u16

Struct Table (n_structs entries):
  name     : u16 len + UTF-8 bytes
  n_fields : u16
  fields[] : (name: str, vtype: ValueType[6B])

Union Table (n_unions entries):
  name     : u16 len + UTF-8 bytes
  n_impls  : u16
  impls[]  : u16 struct_idx

String Pool (n_strings entries):
  s        : u16 len + UTF-8 bytes

Function Table (n_funcs entries):
  name        : u16 len + UTF-8 bytes
  num_regions : u8
  n_params    : u16
  n_rets      : u16
  n_locals    : u16
  params[]    : ValueType[6B]
  rets[]      : ValueType[6B]
  locals[]    : ValueType[6B]
  n_code      : u32
  code[]      : (op: u8, arg0: i64, arg1: i16, rmap_len: u8, rmap: u8[rmap_len])

ValueType (6 bytes):
  kind: u8, struct_idx: i16, elem_kind: i16, region: i8
```
