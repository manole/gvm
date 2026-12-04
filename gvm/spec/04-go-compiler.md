# 04 — Go-to-GVM Compiler, Region Inference & Roadmap

`gvm/go_compiler.py` compiles a region-safe subset of Go into load-time-verified GVM bytecode with **zero heap fallback and zero GC**.

---

## 1. Compilation Pipeline

```text
Go Source (.go)
   |
   v
[1. Lexer & Recursive-Descent Parser]
   |  Structs, interfaces, methods, multi-returns, defer, switch, range, maps, strings, f64
   v
[2. Inline Layout & Closed-Interface Pass]
   |  - Flattens nested structs to exact byte offsets (rejects recursive or heap-pointer fields)
   |  - Discovers all structs implementing each closed interface -> builds UnionDef tables
   v
[3. Function Region Signature Pass]
   |  - Assigns 1 region param per ref-typed parameter (r0, r1, ...)
   |  - Assigns 1 caller-owned output region (r_out) if function returns any ref type
   |  - Reserves local scratch regions (r_s0, r_s1, ...) up to NUM_DATA_STACKS (8)
   v
[4. Region Inference, Multi-Stack Coloring & Codegen]
   |  - Pre-scans returned variables -> allocates them directly on caller's r_out
   |  - Assigns concurrently growing slices (append) to distinct free scratch stacks
   |  - Wraps lexical scopes and loop iterations in MARK / RESET
   |  - Rejects inner-scope escapes & invalid append aliasing with CompileError
   v
[5. Load-Time Bytecode Verification (verify_module)]
   |
   v
Verified GVM Module (.gvm)
```

---

## 2. How Go Constructs Compile to Zero-GC GVM

### 2.1 Caller-Owned Return Regions (`r_out`)
In standard Go, returning a locally allocated slice/struct escapes to the GC heap. In GVM, the compiler adds an implicit output region parameter `<r_out>` to the callee:

```go
func FilterPositive(nums []int64) []int64 {
    var out []int64
    for i := 0; i < len(nums); i++ {
        if nums[i] > 0 {
            out = append(out, nums[i])
        }
    }
    return out
}
```

Compiles to:
```text
fn FilterPositive<r0, r1, ...>(p0: ref<r0, vec<i64>>) -> ref<r1, vec<i64>>:
  VEC_OPEN_I64 r1         // opens directly on caller's output stack r1
  ...
  VEC_PUSH_I64 r1         // bump-appends directly into caller's r1
  ...
  VEC_CLOSE r1
  LOAD_LOCAL 1
  RET                     // zero local allocations, zero copies
```

### 2.2 Multi-Stack Coloring for Concurrent `append`
When two slices grow in the same loop:
```go
var evens []int64
var odds []int64
for i := 1; i <= 6; i++ {
    if i % 2 == 0 { evens = append(evens, i) } else { odds = append(odds, i) }
}
```
The compiler tracks `open_vec_regions` and assigns `evens` to `r0` and `odds` to `r1`. Both stay open simultaneously on separate Data Stacks and are closed + reset cleanly when the scope ends.

### 2.3 Live Open Arenas (`[]RBNode`)
Because `VEC_OPEN_STRUCT` stores the stable slice reference immediately and `VEC_PUSH_STRUCT` updates the length header on every push, a program can interleave `append(nodes, RBNode{...})` with `nodes[i].Left = ...` and helper calls like `RotateLeft(nodes, root, x)` without closing or copying the arena.

When `append(nodes, RBNode{...})` builds the struct literal, the compiler automatically allocates the temporary `RBNode` on a *different* scratch stack `r_tmp`, copies its raw contiguous bytes onto `nodes`'s tip (`VEC_PUSH_STRUCT`), and immediately executes `RESET r_tmp`. Thus inserting 50 nodes uses `2,408` bytes on `S0` and only `48` bytes peak on `S1`.

### 2.4 Constant-Memory Loops
Every `for` and `for range` body opens a fresh lexical scope. Any temporary structs, strings, or scratch slices allocated inside the loop body trigger a `MARK r` on first use and a matching `RESET r` at the end of each iteration. A 1,000-iteration loop allocating 16-byte structs uses **16 bytes peak memory**.

### 2.5 Closed Interfaces → Inline Tagged Unions
```go
type Shape interface { Area() int64 }
type Rect struct { W int64; H int64 }
type Square struct { Side int64 }
```
1. Compiler finds `Rect` (tag `0`) and `Square` (tag `1`) implement `Area()`.
2. Creates `UnionDef("Shape", [Rect, Square])` of size `8 + max(16, 8) = 24B`.
3. Passing `r` to `DoubleArea(s Shape)` emits `UNION_PACK r_scratch, Shape[tag=0]`.
4. Calling `s.Area()` emits a tag switch (`UNION_TAG` → `UNION_UNPACK` → `INVOKE Rect__Area` or `Square__Area`).

### 2.6 `defer`, `switch`, `break`, `continue`, Short-Circuit `&&`/`||`
* **`defer`:** Deferred calls are recorded per function and emitted in LIFO order before every `RET`/`RET_VOID`—*after* return values are saved to temp locals and *before* `RESET` unwinds local marks.
* **`break` / `continue`:** Before jumping out of inner scopes inside a loop, the compiler emits `RESET` (and `VEC_CLOSE`) for any marks opened strictly deeper than the loop's scope.
* **`&&` / `||`:** Compiled with `DUP` + `JMP_IF_FALSE` so the right-hand side is not evaluated when short-circuited (essential for guards like `nodes[z].Parent >= 0 && nodes[nodes[z].Parent].Color == 1`).

---

## 3. Fundamental Zero-GC Restrictions on Go

Because GVM has no heap or GC, the following standard Go patterns are **statically rejected**:

1. **Inner-scope pointer escape:** Assigning a reference created in an inner `MARK`ed scope (`for` / `if`) to an outer variable raises `CompileError: lifetime escape violation`.
2. **Heap pointers / slices / maps inside structs:** Struct fields must be inline primitives or nested inline structs (use integer indices into a Data Stack slice for trees/graphs).
3. **Appending to non-owning slices:** `append` is only valid on a slice variable that owns an open Data Stack tip (not a read-only parameter slice).
4. **Concurrent open containers bound:** At most $K$ (default 8) Data Stacks can hold simultaneously growing containers per thread.
5. **Open runtime boxing (`any` / `reflect`) & detached goroutines sharing mutable pointers:** Disallowed without a heap/GC.

---

## 4. Roadmap

* **Native AOT Backend (C99 / x86-64 via `gcc -O3`):** Compile verified `.gvm` bytecode directly to standalone native Linux ELF binaries using `mmap` Data Stacks, turning `ALLOC` into a single `add` and `RESET` into a single `mov`.
* **Generational Slot-Pool Arenas:** Standard library zero-GC pool for long-lived mutable collections with arbitrary deletions.
* **Scoped Concurrency:** Structured `go` blocks that join before parent `RESET`, plus flat byte-copy channels for detached workers.
* **Extended Types:** `uint64`, `byte`, `[]byte`, `map[string]V`, and `string` slicing/indexing.
