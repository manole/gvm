# GVM: Goose-Model Virtual Machine Specification (v0.2)

> **Detailed Specification Suite:** See [`spec/01-memory-model.md`](spec/01-memory-model.md), [`spec/02-bytecode-isa.md`](spec/02-bytecode-isa.md), [`spec/03-verifier.md`](spec/03-verifier.md), and [`spec/04-go-compiler.md`](spec/04-go-compiler.md) for complete byte layouts, opcode tables, binary wire format, formal verifier rules, and Go compiler internals.

GVM is a stack-based bytecode virtual machine inspired by the JVM, designed around **Goose-style zero-GC memory management**: no heap allocator, no garbage collector, no reference counting, inline contiguous data layouts, and load-time region/lifetime verification.

---

## 1. Memory Model

A GVM thread owns **zero heap memory**. All runtime state lives in three areas:

1. **Call & Operand Stack**
   * Holds activation frames (return PC, locals, operand stack, and saved data-stack marks).
2. **Data Stacks ($S_0, S_1, \dots, S_{K-1}$, default $K = 8$)**
   * Each Data Stack is a contiguous virtual address reservation (e.g., 16 MiB–4 GiB via `mmap`) whose physical pages are committed lazily by the OS.
   * **Allocation:** Bump pointer increment (`sp += align(size)`).
   * **Deallocation:** Scope-exit rollback (`sp = saved_mark`), freeing arbitrarily complex nested data in $O(1)$.
   * **Multiple stacks:** Enables a callee to construct a return value directly on a caller-provided output stack ($S_{\text{out}}$) while allocating temporaries on a local stack ($S_{\text{tmp}}$) that is wiped before returning. Also allows multiple containers to grow concurrently without relocating.
3. **Static Read-Only Segment**
   * Immutable constants, string literals, and struct/type descriptors.

---

## 2. Type System & Inline Layouts

Every value in GVM has a deterministic, pointer-free inline byte layout:

| Type | Representation | Size (bytes) |
| :--- | :--- | :--- |
| `i64` | Signed 64-bit little-endian integer | 8 |
| `f64` | IEEE-754 double (bit-cast in 64-bit operand slot) | 8 |
| `bool` | 64-bit aligned boolean slot | 8 |
| `struct T` | Contiguous fields (including nested inline structs), 8-byte aligned | $\sum \text{size}(f_i)$ |
| `union I` | Closed interface as fixed-size inline tagged union: `[tag: u64][payload]` | $8 + \max_k \text{sizeof}(T_k)$ |
| `vec<T>` | Length-prefixed contiguous array on a Data Stack: `[len: u64][elem_0]...` | $8 + N \cdot \text{sizeof}(T)$ |
| `str` | Length-prefixed UTF-8 bytes on Static segment (`'static`) or Data Stack | $8 + \text{align}_8(\text{len})$ |
| `map<i64,i64>` | Flat open-addressed hash table inline on a Data Stack: `[cap][cnt][slots...]` | $16 + 24 \cdot \text{cap}$ |
| `ref<r, T>` | Non-owning packed 64-bit handle `(stack_id << 56) \| offset` bound to region `r` | 8 |

> **Stable Addresses:** Because a Data Stack's base address never moves and `vec<T>` grows strictly at the active tip of its assigned stack, appending elements never relocates existing elements.

---

## 3. Function Signatures & Region Contracts

Every GVM function declares its **region parameters** explicitly in bytecode metadata:

```text
fn FilterPositive<r0, r1>(nums: ref<r0, vec<i64>>) -> ref<r1, vec<i64>>
```

* Region parameters `r0, r1, ...` are abstract stack slots bound to concrete Data Stacks ($S_0 \dots S_{K-1}$) at each call site via `INVOKE`.
* A function may also declare **local scratch regions** (created with `MARK r` and destroyed with `RESET r`).

---

## 4. Bytecode Instruction Set

### 4.1 Constants, Locals & Arithmetic
* `PUSH_I64 imm64` — Push 64-bit integer.
* `LOAD_LOCAL idx` / `STORE_LOCAL idx` — Read/write local slot.
* `ADD`, `SUB`, `MUL`, `DIV`, `MOD`, `NEG` — `i64` arithmetic.
* `EQ`, `NEQ`, `LT`, `LE`, `GT`, `GE` — Comparisons (push `bool`).
* `NOT`, `AND`, `OR` — Boolean ops.
* `PRINT_I64`, `PRINT_VEC_I64` — Diagnostic output.

### 4.2 Control Flow
* `JMP target` — Unconditional jump.
* `JMP_IF_FALSE target` — Conditional jump.
* `INVOKE func_idx, [r_map...]` — Call function, mapping callee region params to caller regions.
* `RET` / `RET_VOID` — Return from function.

### 4.3 Region & Data-Stack Operations
* `MARK r` — Save current bump pointer of region `r` on the frame's mark stack.
* `RESET r` — Restore region `r`'s bump pointer to its saved mark ($O(1)$ bulk free).
* `ALLOC r, struct_idx` — Bump-allocate zeroed `struct` on `r`; push `ref<r, struct>`.
* `GET_FIELD field_offset` — Pop `ref<r, struct>`, push `i64` field value (or inline sub-ref).
* `SET_FIELD field_offset` — Pop `val`, pop `ref<r, struct>`, write inline field.
* `VEC_OPEN r, elem_type` — Begin a growable `vec<T>` at the active tip of region `r`.
* `VEC_PUSH r` — Append element (for `i64` or inline struct fields) at the tip of `r`.
* `VEC_CLOSE r` — Finalize `vec<T>` length header, push `ref<r, vec<T>>`.
* `VEC_LEN` — Pop `ref<r, vec<T>>`, push `i64` length.
* `VEC_GET elem_size` — Pop `idx`, pop `ref<r, vec<T>>`, bounds-check, push element (or `ref<r, elem>` for structs).
* `VEC_SET elem_size` — Pop `val`, pop `idx`, pop `ref<r, vec<T>>`, bounds-check, store element.

---

## 5. Load-Time Bytecode Verifier Rules

Before any module executes, the GVM bytecode verifier checks every function independently:

1. **Operand Stack Safety:** Every instruction has valid input types; stack height and types agree at all control-flow join points; no underflow.
2. **Structured `MARK`/`RESET` Discipline:** Every `MARK r` has a matching `RESET r` along every path to `RET` (LIFO nesting per region).
3. **No Dangling Return References:** A function returning `ref<r, T>` MUST NOT return a reference whose region `r` has an active local `MARK` in the current frame (i.e. data allocated after a local `MARK r` will be wiped by `RESET r` before returning).
4. **Outlives Invariant:** Storing a reference `ref<r_src, T>` into a container/struct in `r_dst` requires `depth(r_src) <= depth(r_dst)` (source strictly outlives destination).
5. **Tip Exclusivity:** At most one `VEC_OPEN` may be active on a given region `r` at any program point, and no `ALLOC r` or `RESET r` may occur while a `vec` on `r` is open.

---

## 6. Go-to-GVM Compilation Rules (Zero-GC Subset)

The Go compiler (`go_compiler.py`) compiles standard Go syntax to verified GVM bytecode:

* **Allowed & Compiled (v0.2):**
  * Primitives: `int` / `int64`, `float64`, `bool`, `string` (literals in `'static` segment, `+` concatenation on Data Stacks, `==`/`!=`, `len`).
  * `type Name struct { ... }` with primitives and **nested inline structs** (zero internal pointers).
  * Methods (`func (p *T) M(...)` and `func (t T) M(...)`).
  * **Closed interfaces** (`type I interface { ... }`) compiled to fixed-size inline tagged unions (`UNION_PACK` / `UNION_TAG` / `UNION_UNPACK`).
  * Slices `[]int64`, `[]float64`, `[]MyStruct`, `append(s, v)`, `len(s)`, indexing `s[i]`, `s[i] = v`, multi-stack coloring, and caller-owned `<r_out>` returns.
  * Flat inline hash maps: `make(map[int64]int64[, cap])`, `m[k] = v`, `m[k]`, `len(m)`, `delete(m, k)`.
  * Multiple return values (`func F() (T1, T2)`), blank identifier `_`, `defer`, `switch`/`case`/`default`, `break`/`continue`, `for` (C-style, while, infinite, `for i, v := range`).
  * Scoped pointers `&MyStruct{...}` when lifetime is inferable.
* **Statically Rejected (Zero-GC Safety):**
  * Storing a pointer/slice from a shorter-lived inner scope into an outer scope variable.
  * Appending to a slice whose stack tip is no longer owned (aliasing/interleaving conflict when no free stack exists).
  * Global mutable pointer escapes.
