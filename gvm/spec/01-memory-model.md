# 01 — GVM Memory Model & Inline Data Layouts

GVM eliminates the traditional heap allocator, tracing garbage collector, and reference counter. All dynamic memory is managed deterministically through **compiler-directed, virtual-memory-backed Data Stacks** inspired by Wouter van Oortmerssen's **Goose** language.

---

## 1. Execution Memory Regions

Every GVM thread owns three disjoint memory regions:

```text
+-------------------------------------------------------------------+
| 1. Call & Operand Stack (per thread)                              |
|    - Activation frames: pc, locals[], region_map[]                |
|    - Uniform 64-bit operand stack slots                           |
+-------------------------------------------------------------------+
| 2. Data Stacks: S0, S1, ..., S7 (default K = 8 per thread)        |
|    - Each stack is a contiguous OS mmap() virtual reservation     |
|      (default 16 MiB; physical pages committed lazily on touch)   |
|    - Allocation:  sp = align8(sp + size)   [1 bump]               |
|    - Deallocation: sp = saved_mark         [O(1) bulk wipe]       |
+-------------------------------------------------------------------+
| 3. Static Read-Only Segment (stack_id = 0xFE / 'static)           |
|    - Interned UTF-8 string literals                               |
|    - Immutable for process lifetime; never invalidated by RESET   |
+-------------------------------------------------------------------+
```

### Why Multiple Data Stacks ($S_0 \dots S_{K-1}$)?
A single call stack cannot handle two common patterns without copying or a heap:
1. **Caller-Owned Return Values (`r_out`):** When `FilterPositive(nums)` builds a return slice, it allocates the return elements directly onto a caller-provided stack (`r_out`), while placing temporary loop state on a separate scratch stack (`r_tmp`). On return, `RESET r_tmp` wipes all temporaries while leaving `r_out` intact.
2. **Concurrently Growing Containers:** Two slices appended in the same loop (e.g., `evens` and `odds`) cannot share the same stack tip. The compiler colors interfering containers onto distinct Data Stacks ($S_a \neq S_b$), so both grow contiguously without relocating.

---

## 2. Reference Representation

Every reference on the operand stack or in locals is a single packed **64-bit integer** (zero heap wrapper objects):

```text
 63       56 55                                                    0
+-----------+-------------------------------------------------------+
| stack_id  | byte_offset (56-bit unsigned offset within DataStack) |
+-----------+-------------------------------------------------------+
```

* `stack_id ∈ [0, K-1]`: index into the thread's Data Stacks.
* `stack_id = 0xFE`: Static Read-Only Segment (`'static` lifetime).
* **Stable Addresses:** Because a Data Stack's virtual base address never moves and containers only grow at the stack's tip, references into any struct, slice element, or open arena **never dangle due to reallocation**.

---

## 3. Exact Inline Byte Layouts

All values are laid out contiguously with **no internal heap pointers** and **no object headers**. Every primitive slot and allocation boundary is 8-byte aligned.

### 3.1 Primitives
* `i64`: 8-byte signed little-endian integer (`<q`).
* `f64`: 8-byte IEEE-754 double (`<d`), bit-cast to 64-bit integer on the operand stack.
* `bool`: 8-byte slot (`0` = `false`, `1` = `true`).

### 3.2 Inline Structs & Nested Inline Structs
Nested structs are flattened directly into their parent's byte range:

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

Accessing `r.Origin.X` performs zero allocation and zero pointer chasing—it simply adds the static field byte offset to `ref`.

### 3.3 Dynamic Vectors / Slices (`vec<T>`)
Allocated at the active tip of a Data Stack:

```text
Byte Offset:   0          8                8 + sizeof(T)      ...
              +----------+----------------+------------------+---+
vec<T>:       | len: u64 | elem_0 (inline)| elem_1 (inline)  |...|
              +----------+----------------+------------------+---+
```

* On every `VEC_PUSH_*`, `sp` bumps by `sizeof(T)` and the `len` header at offset `0` is updated in place.
* Because `len` is always current and addresses never move, an open `vec<T>` can be read, indexed, and mutated in place while still growing at the tip (enabling zero-GC arenas like `[]RBNode`).

### 3.4 Inline Strings (`str`)
Identical layout in both the `'static` segment and Data Stacks:

```text
Byte Offset:   0          8                     8 + align8(len)
              +----------+---------------------+
str:          | len: u64 | UTF-8 bytes + pad   |
              +----------+---------------------+
```

### 3.5 Flat Inline Hash Map (`map[int64]int64`)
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

### 3.6 Closed Interfaces (Inline Tagged Unions)
Every closed interface `I` implemented by structs $\{T_0, T_1, \dots, T_{m-1}\}$ compiles to a fixed-size inline tagged union:

```text
Byte Offset:   0          8                                  8 + max_k sizeof(T_k)
              +----------+----------------------------------+
union I:      | tag: u64 | concrete struct bytes (inline)   |
              +----------+----------------------------------+
```

* `UNION_PACK` copies the concrete struct's inline bytes into `offset + 8` and writes `tag`.
* `UNION_TAG` reads `tag` at `offset + 0`.
* `UNION_UNPACK` returns `(stack_id, offset + 8)` with zero copying, inheriting the union's exact region and lifetime.

---

## 4. Zero-GC Programming Idioms

| Traditional GC Pattern | Zero-GC GVM Pattern |
| :--- | :--- |
| Trees, linked lists, cyclic graphs (`*Node`) | Flat `[]Node` arena on a Data Stack + `int64` indices (`-1` = NIL) |
| Per-request / per-frame heap allocations | Dedicated Data Stack wrapped in `MARK` / `RESET` per request/iteration |
| Long-lived caches with deletions | Fixed-capacity slot pool / generational index arena on a long-lived Data Stack |
| Interface heap boxing (`Shape`) | Closed-interface inline tagged union (`UNION_PACK` / `UNION_UNPACK`) |
| Detached goroutines sharing mutable pointers | Scoped goroutines (join before `RESET`) or flat byte-copy channels |
