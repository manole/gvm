# GVM: Goose-Model Virtual Machine Specification (v0.2)

GVM is a JVM-inspired, stack-based bytecode virtual machine built around **Goose-style zero-GC memory management** for a region-safe subset of Java: no heap allocator, no garbage collector, no reference counting, inline contiguous pointer-free data layouts, and load-time region/lifetime verification.

---

## 1. Memory Model

A GVM thread owns **zero heap memory**. All runtime state lives in three regions:

```text
+-------------------------------------------------------------------+
| 1. Call & Operand Stack (per thread)                              |
|    - Activation frames: pc, locals[], region_map[]                |
|    - Uniform 64-bit operand stack slots                           |
+-------------------------------------------------------------------+
| 2. Dynamic Data Stack Pool (per thread)                             |
|    - Scratch stacks: S0..S31 (up to 32, lazily allocated via        |
|      OS mmap() / off-heap MemorySegment; Python ref VM uses 8)      |
|    - Long-lived / pooled GvmArena slots: S32..S251 (220 confined /  |
|      pooled auto-growing off-heap arenas per thread)                |
|    - Ephemeral auto-GC arena mount slot: S252 (Arena.ofAuto(),      |
|      unlimited live escaping instances, cross-thread handoff safe)  |
|    - Allocation:   sp = align8(sp + size)   [1 bump]                |
|    - Deallocation: sp = saved_mark          [O(1) bulk wipe]        |
+-------------------------------------------------------------------+
| 3. Static Read-Only Segment (stack_id = 0xFE / 'static)           |
|    - Interned UTF-8 String literals                               |
|    - Immutable for process lifetime; never invalidated by RESET   |
+-------------------------------------------------------------------+
```

### Why Multiple Data Stacks ($S_0 \dots S_{K-1}$)?
1. **Caller-Owned Return Values (`r_out`):** A callee builds its returned `ArrayList` or value object directly on a caller-provided stack (`r_out`) while allocating temporaries on a local scratch stack (`r_tmp`). On return, `RESET r_tmp` wipes all temporaries in $O(1)$ while leaving `r_out` intact.
2. **Concurrently Growing Containers:** Two lists appended in the same loop (e.g., `evens` and `odds`) are colored onto distinct Data Stacks ($S_a \neq S_b$) so both grow contiguously at their respective tips without relocating.

### Packed 64-Bit References
Every reference on the operand stack or in locals is a single packed 64-bit integer (zero JVM object headers or heap wrapper objects):

```text
 63       56 55                                                    0
+-----------+-------------------------------------------------------+
| stack_id  | byte_offset (56-bit unsigned offset within DataStack) |
+-----------+-------------------------------------------------------+
```

* `stack_id ∈ [0, 31]`: thread-local transient scratch Data Stacks (lazily allocated on demand).
* `stack_id ∈ [32, 251]`: attached confined (`GvmArena.open()`) or per-thread pooled (`GvmArena.acquirePooled()`) auto-growing off-heap Data Stacks.
* `stack_id = 252`: ephemeral mount slot for `GvmArena.openAuto()` (`Arena.ofAuto()`) escaping off-heap collections (bound for the duration of a single call and immediately unbound so `GvmRuntime` retains zero strong references).
* `stack_id = 0xFE`: Static Read-Only Segment (`'static`).
* **Stable Relative Handles:** Because every handle stores a base-relative byte offset `(stack_id << 56) | offset` (never a raw native pointer), off-heap arena slabs can **auto-grow (2×)** via segment copy without invalidating any existing handle or reference.

---

## 2. Type System & Exact Inline Byte Layouts

Every value has a deterministic, pointer-free, 8-byte-aligned inline layout with zero object headers:

| Type | Representation | Size (bytes) |
| :--- | :--- | :--- |
| `i64` (`long`/`int`) | Signed 64-bit little-endian integer (`<q`) | 8 |
| `f64` (`double`) | IEEE-754 double (`<d`), bit-cast in 64-bit operand slot | 8 |
| `bool` (`boolean`) | 64-bit aligned boolean (`0` = false, `1` = true) | 8 |
| `struct T` (value class / `record`) | Contiguous fields (including nested inline value classes) | $\sum \text{size}(f_i)$ |
| `union I` (`sealed interface`) | Closed interface as inline tagged union: `[tag: u64][payload]` | $8 + \max_k \text{sizeof}(T_k)$ |
| `vec<T>` (`ArrayList<T>`) | Length-prefixed contiguous array: `[len: u64][elem_0]...` | $8 + N \cdot \text{sizeof}(T)$ |
| `str` (`String`) | Length-prefixed UTF-8 bytes on `'static` or Data Stack | $8 + \text{align}_8(\text{len})$ |
| `map<i64,i64>` (`HashMap<Long, Long>`) | Flat open-addressed hash table: `[cap][cnt][slots...]` | $16 + 24 \cdot \text{cap}$ |
| `ref<r, T>` | Non-owning packed 64-bit handle bound to region `r` | 8 |

### Nested Inline Value Classes
```text
class Point { long x; long y; }          // size = 16B
class Rect  { Point origin; Point size; } // size = 32B

Byte Offset:   0        8        16      24      32
              +--------+--------+-------+-------+
Rect layout:  | orig.x | orig.y | sz.x  | sz.y  |
              +--------+--------+-------+-------+
              ^                 ^
              ref<r, Rect>      GET_SUBSTRUCT_REF(1, off=16) -> ref<r, Point>
```

### Live Open Vectors / Arenas (`ArrayList<T>` / `vec<T>`)
```text
Byte Offset:   0          8                8 + sizeof(T)      ...
              +----------+----------------+------------------+---+
vec<T>:       | len: u64 | elem_0 (inline)| elem_1 (inline)  |...|
              +----------+----------------+------------------+---+
```
On every `VEC_PUSH_*`, `sp` bumps by `sizeof(T)` and `len` at offset `0` is updated in place. Thus an open `vec<T>` can be read, indexed, and mutated in place while still growing at the tip (enabling zero-GC arenas such as `ArrayList<RBNode>`).

### Flat Inline Hash Map (`HashMap<Long, Long>`)
```text
Byte Offset:   0          8            16                   40
              +----------+------------+--------------------+--------------------+---
map:          | cap: u64 | count: u64 | slot_0 (24 bytes)  | slot_1 (24 bytes)  |...
              +----------+------------+--------------------+--------------------+---

Each 24-byte slot: +0 state (0=EMPTY, 1=OCCUPIED, 2=TOMBSTONE), +8 key (i64), +16 val (i64)
```
Capacity is a power of 2 (min 16); probing uses Fibonacci hashing `((key * 11400714819323198485) & 0xFFFFFFFFFFFFFFFF) & (cap - 1)`.

### Closed Interfaces (`sealed interface` → Inline Tagged Unions)
```text
Byte Offset:   0          8                                  8 + max_k sizeof(T_k)
              +----------+----------------------------------+
union I:      | tag: u64 | concrete class bytes (inline)    |
              +----------+----------------------------------+
```

---

## 3. Function Signatures & Region Contracts

Every GVM function explicitly declares its abstract region parameters and return types:

```text
fn Demo__filterPositive<r0, r1, r2, ...>(p0: ref<r0, vec<i64>>) -> ref<r1, vec<i64>>
fn Main__divMod<r0, r1, ...>(p0: i64, p1: i64) -> ref<r0, DivResult>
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
| `0x10`–`0x14` | `ADD`, `SUB`, `MUL`, `DIV`, `MOD` | `[ a, b -> i64 ]` | `DIV`/`MOD` truncate toward zero (Java `/` and `%`); trap on `0` |
| `0x15` | `NEG` | `[ a -> -a ]` | `i64` negation |
| `0x16`–`0x1B` | `EQ`, `NEQ`, `LT`, `LE`, `GT`, `GE` | `[ a, b -> bool ]` | `EQ`/`NEQ` allow `i64` or `bool` |
| `0x1C`–`0x1E` | `NOT`, `AND`, `OR` | `[ bool... -> bool ]` | Short-circuiting `&&`/`\|\|` lowered via jumps |
| `0x50`–`0x53` | `FADD`, `FSUB`, `FMUL`, `FDIV` | `[ a, b -> f64 ]` | `FDIV` traps on `0.0` |
| `0x54` | `FNEG` | `[ a -> -a ]` | `f64` negation |
| `0x55`–`0x5A` | `FEQ`, `FNEQ`, `FLT`, `FLE`, `FGT`, `FGE` | `[ a, b -> bool ]` | IEEE-754 comparisons |
| `0x5B` / `0x5C` | `I64_TO_F64` / `F64_TO_I64` | `[ i64 -> f64 ]` / `[ f64 -> i64 ]` | Numeric conversions (`(double)`, `(long)`/`(int)`) |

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
| `0x64` / `0x65` / `0x66` | `VEC_RESUME_I64` / `_F64` / `_STRUCT` | `arg0: r` [, `arg1: sidx`] | `[ ref<r, vec<T>> -> ]` |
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

## 7. `.jless` / Java-to-GVM Compiler Rules & Restrictions

### Compiled Features (v0.2)
* **Types:** `long`/`int`, `double`, `boolean`, `String`, `ArrayList<T>` (`List<T>`), `HashMap<Long, Long>` (`Map<Long, Long>`), `GvmArena`, `var`.
* **User-Defined Generics (Compile-Time Monomorphization):** Generic value classes & records (`class Box<T>`, `record Pair<A, B>`, `class ListNode<T>`, `class MapSlot<K, V>`), nested generics, diamond constructors, and generic static methods with automatic type inference (`static <T> ArrayList<T> reverse(ArrayList<T> src)`).
* **Classes, Records & Sealed Interfaces:** Flat inline value classes, `record` declarations, nested inline value classes, constructors, static & instance methods, `sealed interface ... permits ...` lowered to inline tagged unions.
* **First-Class Arenas & Region Inference:** Caller-owned `GvmArena` (`AutoCloseable`) for long-lived stateful containers across regular Java calls; automatic `<r_out>` return regions (with inline auto-copy on struct returns); dynamic multi-stack coloring (up to 32 concurrent growing lists per thread); loop bodies wrap scratch allocations in `MARK`/`RESET` for $O(1)$ peak memory.
* **Control Flow:** `if`/`else`, `for` (classic & enhanced `for (T v : list)`), `while`, `switch`/`case`/`default` (`:` and `->`), `break`/`continue`, `try`/`finally` (deterministic cleanup before `RESET`), short-circuiting `&&`/`||`, primitive casts `(double)`/`(long)`/`(int)`.

### Fundamental Zero-GC Restrictions (Statically Rejected)
* **No inner-scope reference escapes** into outer variables or static fields (`CompileError: lifetime escape violation`).
* **No recursive object references or collection fields inside value classes** (use flat `ArrayList<Node>` arenas with `long` indices instead—see `examples/RBTree.java` and `samples/mixed-java-jless/`).
* **No `add()` on non-owning `ArrayList`s** (lists must own an open Data Stack tip or belong to an explicitly passed `GvmArena`).
* **Bounded concurrent open containers** (up to 32 scratch stacks + 221 live `GvmArena`s per thread on the JVM backend).
* **No open `Object` boxing / reflection / dynamic classloading** or detached threads sharing mutable object references.

### Backends & Roadmap
* **JVM `.class` Backend (Implemented — `gvm.compiler.JlessCompiler` + `gvm.runtime.GvmRuntime`/`GvmArena`):** Compiles verified `.jless` files directly into standard JVM `.class` binaries (`0xCAFEBABE`) running on OpenJDK 22+/25 HotSpot alongside regular GC Java (see [`spec/06-jvm-interop-and-jless.md`](spec/06-jvm-interop-and-jless.md)).
* **Native AOT Backend (Roadmap — C99 / x86-64 via Panama FFM / `gcc -O3`):** Compile verified `.gvm` bytecode directly to standalone native ELF/shared libraries with raw `mmap` pointers.
* **Generational Slot Pools** for long-lived mutable collections with deletions, **structured virtual threads (`StructuredTaskScope`)**, and **flat byte-copy queues**.
