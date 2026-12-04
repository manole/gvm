# GVM: Goose-Model Virtual Machine Specification (v0.2)

GVM is a JVM-inspired, stack-based bytecode virtual machine built around **Goose-style zero-GC memory management**: no heap allocator, no garbage collector, no reference counting, inline contiguous pointer-free data layouts, and load-time region/lifetime verification.

---

## 1. Memory Model

A GVM thread owns **zero heap memory**. All runtime state lives in three regions:

```text
+-------------------------------------------------------------------+
| 1. Call & Operand Stack (per thread)                              |
|    - Activation frames: pc, locals[], region_map[]                |
|    - Uniform 64-bit operand stack slots                           |
+-------------------------------------------------------------------+
| 2. Data Stacks: S0, S1, ..., S7 (default K = 8 per thread)        |
|    - Each stack is a contiguous OS mmap() virtual reservation     |
|      (default 16 MiB; physical pages committed lazily on touch)   |
|    - Allocation:   sp = align8(sp + size)   [1 bump]              |
|    - Deallocation: sp = saved_mark          [O(1) bulk wipe]      |
+-------------------------------------------------------------------+
| 3. Static Read-Only Segment (stack_id = 0xFE / 'static)           |
|    - Interned UTF-8 string literals                               |
|    - Immutable for process lifetime; never invalidated by RESET   |
+-------------------------------------------------------------------+
```

### Why Multiple Data Stacks ($S_0 \dots S_{K-1}$)?
1. **Caller-Owned Return Values (`r_out`):** A callee builds its return slice/struct directly on a caller-provided stack (`r_out`) while allocating temporaries on a local scratch stack (`r_tmp`). On return, `RESET r_tmp` wipes all temporaries in $O(1)$ while leaving `r_out` intact.
2. **Concurrently Growing Containers:** Two slices appended in the same loop (e.g., `evens` and `odds`) are colored onto distinct Data Stacks ($S_a \neq S_b$) so both grow contiguously at their respective tips without relocating.

### Packed 64-Bit References
Every reference on the operand stack or in locals is a single packed 64-bit integer (zero heap wrapper objects):

```text
 63       56 55                                                    0
+-----------+-------------------------------------------------------+
| stack_id  | byte_offset (56-bit unsigned offset within DataStack) |
+-----------+-------------------------------------------------------+
```

* `stack_id ∈ [0, K-1]`: index into the thread's Data Stacks.
* `stack_id = 0xFE`: Static Read-Only Segment (`'static`).
* **Stable Addresses:** Because a Data Stack's virtual base address never moves and containers grow strictly at the tip, references into any struct, slice element, or open arena never dangle due to reallocation.

---

## 2. Type System & Exact Inline Byte Layouts

Every value has a deterministic, pointer-free, 8-byte-aligned inline layout with zero object headers:

| Type | Representation | Size (bytes) |
| :--- | :--- | :--- |
| `i64` | Signed 64-bit little-endian integer (`<q`) | 8 |
| `f64` | IEEE-754 double (`<d`), bit-cast in 64-bit operand slot | 8 |
| `bool` | 64-bit aligned boolean (`0` = false, `1` = true) | 8 |
| `struct T` | Contiguous fields (including nested inline structs) | $\sum \text{size}(f_i)$ |
| `union I` | Closed interface as inline tagged union: `[tag: u64][payload]` | $8 + \max_k \text{sizeof}(T_k)$ |
| `vec<T>` | Length-prefixed contiguous array: `[len: u64][elem_0]...` | $8 + N \cdot \text{sizeof}(T)$ |
| `str` | Length-prefixed UTF-8 bytes on `'static` or Data Stack | $8 + \text{align}_8(\text{len})$ |
| `map<i64,i64>` | Flat open-addressed hash table: `[cap][cnt][slots...]` | $16 + 24 \cdot \text{cap}$ |
| `ref<r, T>` | Non-owning packed 64-bit handle bound to region `r` | 8 |

### Nested Inline Structs
```text
type Point struct { X int64; Y int64 }          // size = 16B
type Rect  struct { Origin Point; Size Point }  // size = 32B

Byte Offset:   0       8       16      24      32
              +-------+-------+-------+-------+
Rect layout:  | Orig.X| Orig.Y| Size.X| Size.Y|
              +-------+-------+-------+-------+
              ^               ^
              ref<r, Rect>    GET_SUBSTRUCT_REF(1, off=16) -> ref<r, Point>
```

### Live Open Vectors / Arenas (`vec<T>`)
```text
Byte Offset:   0          8                8 + sizeof(T)      ...
              +----------+----------------+------------------+---+
vec<T>:       | len: u64 | elem_0 (inline)| elem_1 (inline)  |...|
              +----------+----------------+------------------+---+
```
On every `VEC_PUSH_*`, `sp` bumps by `sizeof(T)` and `len` at offset `0` is updated in place. Thus an open `vec<T>` can be read, indexed, and mutated in place while still growing at the tip (enabling zero-GC arenas such as `[]RBNode`).

### Flat Inline Hash Map (`map[int64]int64`)
```text
Byte Offset:   0          8            16                   40
              +----------+------------+--------------------+--------------------+---
map:          | cap: u64 | count: u64 | slot_0 (24 bytes)  | slot_1 (24 bytes)  |...
              +----------+------------+--------------------+--------------------+---

Each 24-byte slot: +0 state (0=EMPTY, 1=OCCUPIED, 2=TOMBSTONE), +8 key (i64), +16 val (i64)
```
Capacity is a power of 2 (min 16); probing uses Fibonacci hashing `((key * 11400714819323198485) & 0xFFFFFFFFFFFFFFFF) & (cap - 1)`.

### Closed Interfaces (Inline Tagged Unions)
```text
Byte Offset:   0          8                                  8 + max_k sizeof(T_k)
              +----------+----------------------------------+
union I:      | tag: u64 | concrete struct bytes (inline)   |
              +----------+----------------------------------+
```

---

## 3. Function Signatures & Region Contracts

Every GVM function explicitly declares its abstract region parameters and return tuple:

```text
fn FilterPositive<r0, r1, r2, r3>(p0: ref<r0, vec<i64>>) -> ref<r1, vec<i64>>
fn DivMod<r0, r1, r2>(p0: i64, p1: i64) -> (i64, i64)
```

* Region parameters `r0, r1, ...` are bound to concrete caller Data Stacks at each `INVOKE`.
* Local scratch scopes are bracketed by `MARK r` and `RESET r`.

---

## 4. Complete Bytecode Instruction Set

### 4.1 Constants, Locals & Stack
| Hex | Mnemonic | Operands | Stack Effect |
| :--- | :--- | :--- | :--- |
| `0x01` | `PUSH_I64` | `arg0: i64` | `[ -> i64 ]` |
| `0x02` | `PUSH_F64` | `arg0: i64 (f64 bits)` | `[ -> f64 ]` |
| `0x03` | `PUSH_BOOL` | `arg0: 0\|1` | `[ -> bool ]` |
| `0x04` | `LOAD_LOCAL` | `arg0: idx` | `[ -> val ]` |
| `0x05` | `STORE_LOCAL` | `arg0: idx` | `[ val -> ]` |
| `0x06` | `POP` | — | `[ val -> ]` |
| `0x07` | `DUP` | — | `[ val -> val, val ]` |

### 4.2 Integer, Float64 & Boolean Ops
| Hex | Mnemonic | Stack Effect | Notes |
| :--- | :--- | :--- | :--- |
| `0x10`–`0x14` | `ADD`, `SUB`, `MUL`, `DIV`, `MOD` | `[ a, b -> i64 ]` | `DIV`/`MOD` truncate toward zero; trap on `0` |
| `0x15` | `NEG` | `[ a -> -a ]` | `i64` negation |
| `0x16`–`0x1B` | `EQ`, `NEQ`, `LT`, `LE`, `GT`, `GE` | `[ a, b -> bool ]` | `EQ`/`NEQ` allow `i64` or `bool` |
| `0x1C`–`0x1E` | `NOT`, `AND`, `OR` | `[ bool... -> bool ]` | Short-circuiting `&&`/`\|\|` lowered via jumps |
| `0x50`–`0x53` | `FADD`, `FSUB`, `FMUL`, `FDIV` | `[ a, b -> f64 ]` | `FDIV` traps on `0.0` |
| `0x54` | `FNEG` | `[ a -> -a ]` | `f64` negation |
| `0x55`–`0x5A` | `FEQ`, `FNEQ`, `FLT`, `FLE`, `FGT`, `FGE` | `[ a, b -> bool ]` | IEEE-754 comparisons |
| `0x5B` / `0x5C` | `I64_TO_F64` / `F64_TO_I64` | `[ i64 -> f64 ]` / `[ f64 -> i64 ]` | Numeric conversions |

### 4.3 Control Flow & Calls
| Hex | Mnemonic | Operands | Stack Effect |
| :--- | :--- | :--- | :--- |
| `0x20` | `JMP` | `arg0: pc` | `[ -> ]` |
| `0x21` | `JMP_IF_FALSE` | `arg0: pc` | `[ bool -> ]` |
| `0x22` | `INVOKE` | `arg0: fidx`, `region_map` | `[ args... -> rets... ]` |
| `0x23` | `RET` | — | `[ rets... -> ]` |
| `0x24` | `RET_VOID` | — | `[ -> ]` |

### 4.4 Regions, Structs, Vectors, Strings, Maps & Unions
| Hex | Mnemonic | Operands | Stack Effect |
| :--- | :--- | :--- | :--- |
| `0x30` / `0x31` | `MARK` / `RESET` | `arg0: r` | `[ -> ]` |
| `0x32` | `ALLOC_STRUCT` | `arg0: r`, `arg1: sidx` | `[ -> ref<r, S> ]` |
| `0x33` / `0x34` | `GET_FIELD` / `SET_FIELD` | `arg0: fidx`, `arg1: off` | `[ ref -> val ]` / `[ ref, val -> ]` |
| `0x3E` | `GET_SUBSTRUCT_REF` | `arg0: fidx`, `arg1: off` | `[ ref<r, P> -> ref<r, C> ]` |
| `0x3F` | `COPY_STRUCT` | `arg0: sidx` | `[ dst_ref, src_ref -> ]` |
| `0x35` / `0x60` / `0x36` | `VEC_OPEN_I64` / `_F64` / `_STRUCT` | `arg0: r` [, `arg1: sidx`] | `[ -> ref<r, vec<T>> ]` |
| `0x37` / `0x61` / `0x38` | `VEC_PUSH_I64` / `_F64` / `_STRUCT` | `arg0: r` [, `arg1: sidx`] | `[ elem -> ]` |
| `0x39` | `VEC_CLOSE` | `arg0: r` | `[ -> ]` |
| `0x3A` | `VEC_LEN` | — | `[ vec_ref -> i64 ]` |
| `0x3B` / `0x3C` | `VEC_GET_I64` / `VEC_SET_I64` | — | `[ vec, i -> i64 ]` / `[ vec, i, v -> ]` |
| `0x62` / `0x63` | `VEC_GET_F64` / `VEC_SET_F64` | — | `[ vec, i -> f64 ]` / `[ vec, i, v -> ]` |
| `0x3D` | `VEC_GET_ELEM_REF` | `arg0: sidx` | `[ vec, i -> ref<r, S> ]` |
| `0x70` | `PUSH_STR_LIT` | `arg0: pool_idx` | `[ -> ref<static, str> ]` |
| `0x71` | `STR_CONCAT` | `arg0: r` | `[ a, b -> ref<r, str> ]` |
| `0x72` / `0x73` | `STR_LEN` / `STR_EQ` | — | `[ s -> i64 ]` / `[ a, b -> bool ]` |
| `0x78` | `MAP_NEW` | `arg0: r`, `arg1: cap` | `[ -> ref<r, map> ]` |
| `0x79`–`0x7C` | `MAP_SET`, `MAP_GET`, `MAP_LEN`, `MAP_DELETE` | — | Inline hash map ops |
| `0x80` | `UNION_PACK` | `arg0: r`, `arg1: (u<<8)\|tag` | `[ ref<_, S> -> ref<r, U> ]` |
| `0x81` / `0x82` | `UNION_TAG` / `UNION_UNPACK` | — / `arg0: sidx` | `[ u -> i64 ]` / `[ u -> ref<r, S> ]` |
| `0x40`–`0x44` | `PRINT_I64`, `PRINT_VEC_I64`, `PRINT_F64`, `PRINT_BOOL`, `PRINT_STR` | — | `[ val -> ]` |

---

## 5. Binary `.gvm` v2 Wire Format

All integers are little-endian:

```text
Header (14B)  : magic="GVM\x02", n_structs(u16), n_unions(u16), n_strings(u16), n_funcs(u16), entry(u16)
Struct Table  : [name(u16+utf8), n_fields(u16), (fname, ValueType[6B])*]
Union Table   : [name(u16+utf8), n_impls(u16), impl_sidx(u16)*]
String Pool   : [str(u16+utf8)*]
Function Table: [name, num_regions(u8), n_params(u16), n_rets(u16), n_locals(u16),
                 params[], rets[], locals[], n_code(u32),
                 (op:u8, arg0:i64, arg1:i16, rmap_len:u8, rmap:u8[])*]
ValueType (6B): kind(u8), struct_idx(i16), elem_kind(i16), region(i8)
```

---

## 6. Load-Time Bytecode Verifier

Before execution, `verify_module(module)` runs per-function worklist abstract interpretation over:

```text
AbstractVal = (vtype: ValueType, mark_depth: int)   // 0 = caller/'static, >0 = local MARK depth
FrameState  = (stack, locals, mark_depths[num_regions], open_vecs[num_regions])
```

### Enforced Invariants
1. **Operand Stack & Join-Point Soundness:** Stack heights, types, `mark_depths`, and `open_vecs` must agree at every control-flow merge; merged `mark_depth` takes `max` (conservatively shorter lifetime).
2. **Structured `MARK`/`RESET` Nesting:** Every `MARK r` has a matching `RESET r` on all paths before `RET`/`RET_VOID`. On `RESET r`, any live `ref<r, _>` on the operand stack with `mark_depth > new_depth` is **rejected**; matching locals are invalidated (`None`) so subsequent loads fail.
3. **No Dangling Returns:** Every returned `ref<r, T>` (where `r >= 0`) must have `mark_depth == 0`.
4. **Outlives Rule (`SET_FIELD`):** Storing `ref` `val` into struct `dst` requires `val.mark_depth <= dst.mark_depth`.
5. **Stack-Tip Exclusivity:** While `open_vecs[r]` is active, no other allocating/marking op may target `r`; read/in-place-write ops (`VEC_LEN`, `VEC_GET_*`, `VEC_SET_*`, `VEC_GET_ELEM_REF`) remain legal.
6. **Call-Site Region Aliasing (`INVOKE`):** Passing a caller region `cr` with an open vec is permitted *only* if `callee` performs no allocating/marking ops on the corresponding callee region `c_r`.

---

## 7. Go-to-GVM Compiler Rules & Restrictions

### Compiled Features (v0.2)
* **Types:** `int`/`int64`, `float64`, `bool`, `string`, `[]int64`, `[]float64`, `[]Struct`, `map[int64]int64`.
* **Structs & Interfaces:** Flat inline structs, nested inline structs, value & pointer methods, closed interfaces lowered to inline tagged unions.
* **Region Inference:** Returned slices/structs/strings automatically receive caller-owned `<r_out>`; concurrently growing slices are graph-colored onto separate Data Stacks; loop bodies automatically wrap scratch allocations in `MARK`/`RESET` for $O(1)$ peak memory.
* **Control Flow:** `if`/`else`, `for` (C-style, while, infinite, `for i, v := range`), `switch`/`case`/`default`, `break`/`continue`, `defer` (LIFO before `RESET`), multiple return values, `_`, short-circuiting `&&`/`||`.

### Fundamental Zero-GC Restrictions (Statically Rejected)
* **No inner-scope pointer escapes** into outer variables or globals (`CompileError: lifetime escape violation`).
* **No heap pointer/slice/map fields inside structs** (use flat `[]Node` arenas with `int64` indices instead—see `examples/rbtree.go`).
* **No `append` on non-owning slices** (slices must own an open Data Stack tip).
* **Bounded concurrent open containers** (at most $K = 8$ simultaneously growing containers per thread).
* **No open `any` / `reflect` boxing** or detached goroutines sharing mutable pointers.

### Roadmap
* **Native AOT Backend (C99 / x86-64 via `gcc -O3`):** Compile verified `.gvm` bytecode straight to standalone native ELF binaries with `mmap` Data Stacks (`ALLOC` = 1 `add`, `RESET` = 1 `mov`).
* **Generational Slot Pools** for long-lived mutable collections with deletions, **scoped goroutines**, and **byte-copy channels**.
