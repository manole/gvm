# 04 — Java-to-GVM Compiler, Region Inference & Roadmap

`gvm/java_compiler.py` compiles a region-safe subset of Java into load-time-verified GVM bytecode with **zero heap fallback and zero GC**.

---

## 1. Compilation Pipeline

```text
Java Source (.java)
   |
   v
[1. Lexer & Recursive-Descent Parser]
   |  Classes, records, sealed interfaces, constructors, static/instance methods,
   |  try/finally, switch, enhanced for-each, HashMap, ArrayList, String, double, casts
   v
[2. Inline Layout & Sealed-Interface Pass]
   |  - Flattens nested value classes/records to exact byte offsets
   |    (rejects recursive reference fields or heap collection fields)
   |  - Resolves sealed interface permits/implements -> builds UnionDef tables
   v
[3. Method Region Signature Pass]
   |  - Assigns 1 region param per ref-typed parameter (including `this`: r0, r1, ...)
   |  - Assigns 1 caller-owned output region (r_out) if method returns any ref type
   |  - Reserves remaining Data Stacks as local scratch regions up to NUM_DATA_STACKS (8)
   v
[4. Region Inference, Multi-Stack Coloring & Codegen]
   |  - Pre-scans returned variables -> allocates them directly on caller's r_out
   |  - Assigns concurrently growing ArrayLists (.add) to distinct free scratch stacks
   |  - Wraps lexical scopes and loop iterations in MARK / RESET
   |  - Rejects inner-scope escapes & invalid .add() tip aliasing with CompileError
   v
[5. Load-Time Bytecode Verification (verify_module)]
   |
   v
Verified GVM Module (.gvm)
```

---

## 2. How Java Constructs Compile to Zero-GC GVM

### 2.1 Caller-Owned Return Regions (`r_out`)
In standard Java, returning a newly allocated `ArrayList` or value object escapes to the GC heap. In GVM, the compiler adds an implicit output region parameter `<r_out>` to the callee:

```java
static ArrayList<Long> filterPositive(ArrayList<Long> nums) {
    ArrayList<Long> out = new ArrayList<>();
    for (long i = 0; i < nums.size(); i++) {
        if (nums.get(i) > 0) {
            out.add(nums.get(i));
        }
    }
    return out;
}
```

Compiles to:
```text
fn Demo__filterPositive<r0, r1, ...>(p0: ref<r0, vec<i64>>) -> ref<r1, vec<i64>>:
  VEC_OPEN_I64 r1         // opens directly on caller's output stack r1
  ...
  VEC_PUSH_I64 r1         // bump-appends directly into caller's r1
  ...
  VEC_CLOSE r1
  LOAD_LOCAL 1
  RET                     // zero local allocations, zero copies
```

### 2.2 Multi-Stack Coloring for Concurrent `ArrayList.add`
When two lists grow in the same loop:
```java
ArrayList<Long> evens = new ArrayList<>();
ArrayList<Long> odds = new ArrayList<>();
for (long i = 1; i <= 6; i++) {
    if (i % 2 == 0) { evens.add(i); } else { odds.add(i); }
}
```
The compiler tracks `open_vec_regions` and assigns `evens` to `r0` and `odds` to `r1`. Both stay open simultaneously on separate Data Stacks and are closed + reset cleanly when the scope ends.

### 2.3 Live Open Arenas (`ArrayList<RBNode>`)
Because `VEC_OPEN_STRUCT` stores the stable list reference immediately and `VEC_PUSH_STRUCT` updates the length header on every push, a Java program can interleave `nodes.add(new RBNode(...))` with `nodes.get(i).left = ...` and helper calls like `rotateLeft(nodes, root, x)` without closing or copying the arena.

When `nodes.add(new RBNode(...))` constructs the temporary `RBNode`, the compiler automatically allocates it on a *different* scratch stack `r_tmp`, copies its raw contiguous bytes onto `nodes`'s tip (`VEC_PUSH_STRUCT`), and immediately executes `RESET r_tmp`. Thus inserting 50 nodes uses `2,408` bytes on `S0` and only `48` bytes peak on `S1`.

### 2.4 Constant-Memory Loops
Every `for`, enhanced `for (T v : list)`, and `while` body opens a fresh lexical scope. Any temporary value objects, `String`s, or scratch lists allocated inside the loop body trigger a `MARK r` on first use and a matching `RESET r` at the end of each iteration. A 1,000-iteration loop allocating 16-byte `Pair` objects uses **16 bytes peak memory**.

### 2.5 Records & Inline Multi-Field Return Values
Java `record` declarations compile to flat inline value classes with synthesized canonical constructors and zero-cost field accessors (`r.quot()`, `r.rem()`):
```java
record SearchResult(long val, boolean found) {}
```
Returning `new SearchResult(val, true)` allocates directly on the caller's `r_out` stack—no heap allocation and no GC.

### 2.6 Sealed Interfaces → Inline Tagged Unions
```java
sealed interface Shape permits Rect, Square {
    long area();
}
final class Rect implements Shape { long w; long h; ... }
final class Square implements Shape { long side; ... }
```
1. Compiler validates permitted classes `Rect` (tag `0`) and `Square` (tag `1`) implement `area()`.
2. Creates `UnionDef("Shape", [Rect, Square])` of size `8 + max(16, 8) = 24B`.
3. Passing `r` to `doubleArea(Shape s)` emits `UNION_PACK r_scratch, Shape[tag=0]`.
4. Calling `s.area()` emits a tag switch (`UNION_TAG` → `UNION_UNPACK` → `INVOKE Rect__area` or `Square__area`).

### 2.7 `try`/`finally`, `switch`, `break`, `continue`, Short-Circuit `&&`/`||`
* **`try`/`finally`:** Active `finally` blocks run from innermost to outermost on normal exit and before every `return`, `break`, or `continue` leaving the `try`—*after* return values are saved to temp locals and *before* `RESET` unwinds local marks.
* **`break` / `continue`:** Before jumping out of inner scopes inside a loop or `switch`, the compiler runs enclosing `finally` blocks and emits `RESET` (and `VEC_CLOSE`) for any marks opened strictly deeper than the target construct's scope.
* **`&&` / `||`:** Compiled with `DUP` + `JMP_IF_FALSE` so the right-hand side is not evaluated when short-circuited (essential for guards like `nodes.get(z).parent >= 0 && nodes.get(nodes.get(z).parent).color == 1`).

---

## 3. Fundamental Zero-GC Restrictions on Java

Because GVM has no heap or GC, the following standard Java patterns are **statically rejected**:

1. **Inner-scope reference escape:** Assigning an object reference created in an inner `MARK`ed scope (`for` / `while` / `if`) to an outer variable raises `CompileError: lifetime escape violation`.
2. **Recursive object references or collection fields inside value classes:** Value class / `record` fields must be primitives (`long`, `int`, `double`, `boolean`) or non-cyclic nested inline value classes (use `long` indices into an `ArrayList<Node>` arena for trees/graphs).
3. **Mutating non-owning lists:** `ArrayList.add()` is only valid on a list variable that owns an open Data Stack tip (not a read-only parameter list).
4. **Concurrent open containers bound:** At most $K$ (default 8) Data Stacks can hold simultaneously growing containers per thread.
5. **Open `Object` boxing, reflection, dynamic classloading & detached shared-memory threads:** Disallowed without a heap/GC.

See [`05-java-limitations-and-examples.md`](05-java-limitations-and-examples.md) for the complete breakdown of architectural vs. v0.2 compiler limitations and side-by-side rejected/valid Java code examples.

---

## 4. Roadmap

* **Native AOT Backend (C99 / x86-64 via `gcc -O3`):** Compile verified `.gvm` bytecode directly to standalone native Linux ELF binaries using `mmap` Data Stacks, turning `ALLOC` into a single `add` and `RESET` into a single `mov`.
* **Generational Slot-Pool Arenas:** Standard library zero-GC pool for long-lived mutable collections with arbitrary deletions.
* **Structured Concurrency:** Scoped virtual threads (`StructuredTaskScope`) that join before parent `RESET`, plus flat byte-copy queues for detached workers.
* **Extended Types:** `byte`, `char`, `short`, `float`, `byte[]`, `HashMap<String, V>`, and `String` slicing/indexing (`charAt`, `substring`).
