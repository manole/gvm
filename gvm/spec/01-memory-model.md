# 01 — GVM Memory Model & Inline Data Layouts

GVM eliminates the traditional JVM heap allocator, tracing garbage collector, and reference counter. All dynamic memory is managed deterministically through **compiler-directed, virtual-memory-backed Data Stacks** inspired by Wouter van Oortmerssen's **Goose** language.

---

## 1. Execution Memory Regions

Every GVM thread owns three disjoint memory regions:

```text
+-------------------------------------------------------------------+
| 1. Call & Operand Stack (per thread)                              |
|    - Activation frames: pc, locals[], region_map[]                |
|    - Uniform 64-bit operand stack slots                           |
+-------------------------------------------------------------------+
| 2. Dynamic Data Stack Pool (per thread)                             |
|    - Scratch stacks: S0..S31 (up to 32 lazily-allocated off-heap    |
|      MemorySegments / OS mmap() reservations; Python VM uses 8)     |
|    - Confined / pooled GvmArena slots: S32..S251 (220 auto-growing  |
|      off-heap arenas per thread; pooled up to 16 warm per thread)   |
|    - Ephemeral auto-GC arena mount slot: S252 (Arena.ofAuto() for   |
|      escaping instances — unlimited live count, cross-thread safe)  |
|    - Allocation:  sp = align8(sp + size)   [1 bump]                 |
|    - Deallocation: sp = saved_mark         [O(1) bulk wipe]         |
+-------------------------------------------------------------------+
| 3. Static Read-Only Segment (stack_id = 0xFE / 'static)           |
|    - Interned UTF-8 String literals                               |
|    - Immutable for process lifetime; never invalidated by RESET   |
+-------------------------------------------------------------------+
```

### Why Multiple Data Stacks ($S_0 \dots S_{K-1}$)?
A single call stack cannot handle two common patterns without copying or a heap:
1. **Caller-Owned Return Values (`r_out`):** When `filterPositive(nums)` builds a return `ArrayList<Long>`, it allocates the return elements directly onto a caller-provided stack (`r_out`), while placing temporary loop state on a separate scratch stack (`r_tmp`). On return, `RESET r_tmp` wipes all temporaries while leaving `r_out` intact.
2. **Concurrently Growing Containers:** Two lists appended in the same loop (e.g., `evens` and `odds`) cannot share the same stack tip. The compiler colors interfering containers onto distinct Data Stacks ($S_a \neq S_b$), so both grow contiguously without relocating.

---

## 2. Reference Representation

Every reference on the operand stack or in locals is a single packed **64-bit integer** (zero JVM object headers or heap wrapper objects):

```text
 63       56 55                                                    0
+-----------+-------------------------------------------------------+
| stack_id  | byte_offset (56-bit unsigned offset within DataStack) |
+-----------+-------------------------------------------------------+
```

* `stack_id ∈ [0, 31]`: thread-local transient scratch Data Stacks (lazily allocated on first use).
* `stack_id ∈ [32, 251]`: attached confined (`GvmArena.open()`) or per-thread pooled (`GvmArena.acquirePooled()`) auto-growing off-heap Data Stacks.
* `stack_id = 252`: ephemeral mount slot for `GvmArena.openAuto()` (`Arena.ofAuto()`), bound per call and unbound on exit so `GvmRuntime` holds zero strong references to escaping collections.
* `stack_id = 0xFE`: Static Read-Only Segment (`'static` lifetime).
* **Stable Relative Handles & Auto-Growth:** Because every reference stores a base-relative `(stack_id, byte_offset)` pair rather than an absolute pointer, off-heap `GvmArena` segments transparently **auto-grow 2×** on overflow (`MemorySegment.copy`) while keeping 100% of existing handles valid.

---

## 3. Exact Inline Byte Layouts

All values are laid out contiguously with **no internal heap pointers** and **no object headers**. Every primitive slot and allocation boundary is 8-byte aligned.

### 3.1 Primitives
* `i64` (`long`/`int`): 8-byte signed little-endian integer (`<q`).
* `f64` (`double`): 8-byte IEEE-754 double (`<d`), bit-cast to 64-bit integer on the operand stack.
* `bool` (`boolean`): 8-byte slot (`0` = `false`, `1` = `true`).

### 3.2 Inline Value Classes, Records & Nested Inline Objects
Nested value classes are flattened directly into their enclosing object's byte range (similar to Project Valhalla flattened value objects):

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

Accessing `r.origin.x` performs zero allocation and zero pointer chasing—it simply adds the static field byte offset to `ref`.

### 3.3 Dynamic Vectors / Lists (`ArrayList<T>` / `vec<T>`)
Allocated at the active tip of a Data Stack:

```text
Byte Offset:   0          8                8 + sizeof(T)      ...
              +----------+----------------+------------------+---+
vec<T>:       | len: u64 | elem_0 (inline)| elem_1 (inline)  |...|
              +----------+----------------+------------------+---+
```

* On every `VEC_PUSH_*`, `sp` bumps by `sizeof(T)` and the `len` header at offset `0` is updated in place.
* Because `len` is always current and addresses never move, an open `vec<T>` can be read, indexed, and mutated in place while still growing at the tip (enabling zero-GC arenas like `ArrayList<RBNode>`).

### 3.4 Inline Strings (`String` / `str`)
Identical layout in both the `'static` segment and Data Stacks:

```text
Byte Offset:   0          8                     8 + align8(len)
              +----------+---------------------+
str:          | len: u64 | UTF-8 bytes + pad   |
              +----------+---------------------+
```

### 3.5 Flat Inline Hash Map (`HashMap<Long, Long>`)
An open-addressed linear-probing hash table allocated as a single contiguous block on a Data Stack:

```text
Byte Offset:   0          8            16                   40
              +----------+------------+--------------------+--------------------+---
map:          | cap: u64 | count: u64 | slot_0 (24 bytes)  | slot_1 (24 bytes)  |...
              +----------+------------+--------------------+--------------------+---

Each 24-byte slot:
  +0: state (u64)  -> 0 = EMPTY, 1 = OCCUPIED, 2 = TOMBSTONE
  +8: key   (i64)
  +16: val  (i64)
```

* Capacity is rounded up to a power of 2 (minimum 16).
* Hash function: Fibonacci hashing `((key * 11400714819323198485) & 0xFFFFFFFFFFFFFFFF) & (cap - 1)`.
* Freed in a single $O(1)$ `RESET` with zero per-entry teardown.

### 3.6 Closed Interfaces (`sealed interface` → Inline Tagged Unions)
Every `sealed interface I permits T0, T1, ...` implemented by value classes $\{T_0, T_1, \dots, T_{m-1}\}$ compiles to a fixed-size inline tagged union:

```text
Byte Offset:   0          8                                  8 + max_k sizeof(T_k)
              +----------+----------------------------------+
union I:      | tag: u64 | concrete class bytes (inline)    |
              +----------+----------------------------------+
```

* `UNION_PACK` copies the concrete value object's inline bytes into `offset + 8` and writes `tag`.
* `UNION_TAG` reads `tag` at `offset + 0`.
* `UNION_UNPACK` returns `(stack_id, offset + 8)` with zero copying, inheriting the union's exact region and lifetime.

---

## 4. Zero-GC Java Programming Idioms

| Traditional GC Java Pattern | Zero-GC GVM Pattern |
| :--- | :--- |
| Trees, linked lists, cyclic graphs (`Node next`) | Flat `ArrayList<Node>` arena on a Data Stack + `long` indices (`-1` = NIL) |
| Per-request / per-frame heap allocations (`new Obj()`) | Dedicated Data Stack wrapped in `MARK` / `RESET` per request/iteration |
| Local or long-lived indexes used from regular Java | Idiomatic `JLRBTree t = JLRBTree.create();` — `GvmScopeOptimizer` auto-injects pooled zero-GC arenas for locals (`0 B` heap) and keeps escaping instances on `Arena.ofAuto()` (or explicit `GvmArena.open()`) |
| Generic containers (`ListNode<T>`, `MapSlot<K, V>`) | Compile-time monomorphized inline structs (`ListNode$Point` = 24B, `MapSlot$Long$Point` = 32B) |
| Interface heap boxing (`Shape`) | `sealed interface` inline tagged union (`UNION_PACK` / `UNION_UNPACK`) |
| Unstructured threads sharing mutable heap graphs | Scoped virtual threads (`StructuredTaskScope`, join before `RESET`) or flat byte-copy queues |
