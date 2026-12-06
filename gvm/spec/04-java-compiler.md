# 04 — `.jless` / Java-to-GVM Compiler, Monomorphization, Region Inference & Roadmap

GVM provides two compiler implementations targeting the verified zero-GC GVM bytecode IR:
* **Pure-Java `.jless` → JVM `.class` compiler (`gvm/compiler/`):** `Parser.java`, `Monomorphizer.java`, `Codegen.java`, `Verifier.java`, `JvmClassEmitter.java`, `JlessCompiler.java`, and **`GvmScopeOptimizer.java`** (compiles `.jless` directly to HotSpot `.class` binaries with `GvmManaged` arena-free APIs, user-defined generics, package resolution, `--emit-stubs`, and automatic JDK 25 bytecode escape analysis & zero-GC scope injection for `.java` callers).
* **Python reference compiler (`gvm/java_compiler.py` + `gvm/jvm_backend.py`):** Compiles `.java`/`.jless` to `.gvm` binaries (for the `mmap` Python interpreter) or `.class` files.

---

## 1. Compilation Pipeline

```text
Zero-GC Java Source (.jless / .java)
   |
   v
[1. Lexer & Recursive-Descent Parser (Parser.java)]
   |  Classes, records, generic templates (<T>, <K, V>), sealed interfaces, constructors,
   |  static/instance methods, GvmArena params, try/finally, switch, for-each, casts
   v
[2. Compile-Time Monomorphization Pass (Monomorphizer.java)]
   |  - Specializes generic value classes & records (e.g., ListNode<Point> -> ListNode$Point)
   |  - Resolves diamond constructors (`new ListNode<>(...)`) and nested generics
   |  - Specializes generic static methods with automatic type argument inference
   v
[3. Inline Layout & Sealed-Interface Pass (Codegen.java)]
   |  - Flattens nested value classes/records to exact byte offsets
   |    (rejects recursive/cyclic value class fields and collection/String fields)
   |  - Resolves sealed interface permits/implements -> builds UnionDef tables
   v
[4. Method Region Signature Pass]
   |  - If first param is `GvmArena`, binds r0 to the caller-owned arena (and binds ref params/return to r0)
   |  - Otherwise assigns 1 region param per ref-typed parameter (including `this`) and 1 caller-owned r_out
   |  - Dynamically sizes scratch regions (4 up to NUM_DATA_STACKS = 32) based on concurrent list count
   v
[5. Region Inference, Multi-Stack Coloring & Codegen]
   |  - Allocates returned variables on r_out (and auto-copies inline structs to r_out on return)
   |  - Allocates `new ArrayList<>(arena)` on r_arena; resumes/closes tip on arena `.add()`
   |  - Emplaces `list.add(new T(...))` directly at stack tip via `VEC_EMPLACE_STRUCT` + recursive
   |    trivial constructor field inlining (zero temp struct, zero copy, zero per-iteration MARK/RESET)
   |  - Colors concurrently growing ArrayLists onto distinct scratch stacks (up to 32 per thread)
   |  - Wraps lexical scopes and loop iterations in lazy MARK / RESET
   |  - Rejects inner-scope escapes & non-owning .add() with CompileException
   v
[6. Load-Time Bytecode Verification (Verifier.verifyModule)]
   |
   v
[7. Binary Backend: JvmClassEmitter (.class with GvmManaged API) or .gvm v2]
   |
   v
[8. Post-javac Scope Optimization (GvmScopeOptimizer via JDK 25 java.lang.classfile)]
   |  - Live-range escape analysis + inter-procedural borrow-safe helper synthesis (`helper$gvm`)
   |  - Enforces `@ZeroGc` strict zero-escape contract at build time
   |  - Non-escaping locals -> scalar-replaced to (pooled GvmArena, long handle) + finally release (0 B heap)
   |  - Escaping collections -> kept on Arena.ofAuto() off-heap (zero manual close())
```

---

## 2. How `.jless` / Java Constructs Compile to Zero-GC GVM

### 2.1 Compile-Time Monomorphized User-Defined Generics
Because `.jless` has no heap or `Object` boxing, generic classes and methods are specialized at compile time into concrete inline layouts ([`Monomorphizer.java`](../compiler/Monomorphizer.java)):
```java
static class MapSlot<K, V> {
    long state;
    K key;
    V value;
}

static <T> ArrayList<T> reverse(ArrayList<T> src) { ... }
```
* `MapSlot<Long, Point>` specializes to `MapSlot$Long$Point` (32 contiguous bytes: `state@0`, `key@8`, `value.x@16`, `value.y@24`).
* `reverse(points)` infers `T = Point` and emits `reverse$Point`, allocating the reversed `ArrayList<Point>` directly onto caller's `r_out`.

### 2.2 First-Class `GvmArena`, `GvmManaged` Instance APIs & Automatic Scope Injection
Methods taking `GvmArena arena` as their first parameter operate directly on a caller-owned off-heap Data Stack (`S32..S251` confined/pooled, or `S252` ephemeral `Arena.ofAuto()`) that persists across calls from regular Java:
```java
public static ArrayList<RBNode> create(GvmArena arena) {
    ArrayList<RBNode> nodes = new ArrayList<>(arena);
    return nodes;
}

public static long insert(GvmArena arena, ArrayList<RBNode> nodes, long root, long key, long val) {
    long idx = nodes.size();
    nodes.add(new RBNode(key, val, 1, -1, -1, -1)); // VEC_RESUME_STRUCT -> VEC_PUSH_STRUCT -> VEC_CLOSE
    return linkAndFix(nodes, root, idx);
}
```
In addition to the explicit `public static ... (GvmArena, ...)` methods, `JvmClassEmitter` automatically marks the class with `implements gvm.runtime.GvmManaged`, emits `SourceFile` (`*.jless`) debug attributes, and generates **arena-free factories** (`JLRBTree.create()`, `JLHashMap.create()`) and **instance methods** (`tree.insert(k, v)`, `tree.lookup(k)`, `tree.remove(k)`, `tree.size()`, `tree.offHeapBytes()`, `tree.toString()`). After `javac` compiles regular `.java` callers, [`GvmScopeOptimizer.java`](../compiler/GvmScopeOptimizer.java) performs live-range escape analysis and **inter-procedural borrow-safe helper rewriting** (`helper$gvm`), enforces `@ZeroGc` contracts (failing the build on unexpected escapes), scalar-replaces non-escaping locals onto per-thread pooled zero-GC arenas (`0 B` heap, 16 MiB retention cap, deterministic `finally` release), and leaves escaping instances on GC-managed `Arena.ofAuto()` off-heap slabs. The explicit bridge continues to validate `arena.enterRuntime()` (throwing `IllegalStateException` if closed) and `arena.validateRef(handle)` (throwing `IllegalArgumentException` on cross-arena mismatch).

### 2.3 Caller-Owned Return Regions (`r_out`) & Auto-Copy Struct Returns
* Returning a newly allocated `ArrayList` or value object allocates directly onto caller's `<r_out>` with zero copies.
* Returning a value-class field or arena element (e.g. `Box<Point>.get()` returning `this.value` or `headValue(arena, head)`) automatically copies the struct's inline bytes onto caller's `<r_out>` (`ALLOC_STRUCT r_out` + `COPY_STRUCT`) before any local `RESET`, guaranteeing the returned struct never dangles.

### 2.4 Dynamic Multi-Stack Coloring (Up to 32 Concurrent Lists)
Each function scans its list declarations and requests as many scratch stacks as needed (up to 32 per thread, lazily allocated by `GvmRuntime`). For example, `JLArrayList.partitionTwelveBuckets` in `samples/mixed-java-jless/` grows **12 `ArrayList<Long>`s concurrently** inside one loop.

### 2.5 Constant-Memory Loops & Live Open Arenas
* Loop bodies (`for`, enhanced `for-each`, `while`) open a fresh lexical scope with automatic `MARK`/`RESET`, keeping temporary struct allocations $O(1)$ across arbitrary iterations.
* Live open arenas (`ArrayList<RBNode>`, `ArrayList<ListNode<T>>`, `ArrayList<MapSlot<K, V>>`) can be read, mutated, and passed to read/update helpers while open.

### 2.6 Sealed Interfaces → Inline Tagged Unions
`sealed interface Shape permits Rect, Square` compiles to a fixed-size inline tagged union (`[tag: u64][payload]`), lowering polymorphic dispatch to `UNION_TAG` → `UNION_UNPACK` → `INVOKE`.

### 2.7 `try`/`finally`, `switch`, `break`, `continue`, Short-Circuit `&&`/`||`
* **`try`/`finally`:** Active `finally` blocks run from innermost to outermost on normal exit and before any `return`, `break`, or `continue` leaving the `try`—after saving return values and before `RESET`.
* **`&&` / `||`:** Lowered with `DUP` + `JMP_IF_FALSE` for strict short-circuit evaluation.

---

## 3. Fundamental Zero-GC Restrictions on Java

1. **Inner-scope reference escape:** Assigning an inner-scope reference to an outer variable raises `CompileException: lifetime escape violation`.
2. **Recursive references or collection/`String` fields inside value classes:** Value class fields must be primitives or non-cyclic nested inline value classes (use `long` indices into an `ArrayList<Node>` arena).
3. **Mutating non-owning lists:** `ArrayList.add()` is only legal on an owning local variable or an arena-bound parameter in a `GvmArena` method.
4. **Concurrent open containers bound:** Up to 32 transient scratch stacks + 220 confined/pooled `GvmArena`s per thread on the JVM backend (plus unlimited escaping `Arena.ofAuto()` instances via ephemeral `S252` mounting).
5. **Open `Object` boxing, reflection, dynamic classloading & detached shared-memory threads:** Disallowed without a heap/GC.

See [`05-java-limitations-and-examples.md`](05-java-limitations-and-examples.md) for side-by-side rejected/valid examples and [`06-jvm-interop-and-jless.md`](06-jvm-interop-and-jless.md) for JVM `.class` interop and benchmarks.

---

## 4. Roadmap

* **Native AOT Backend (C99 / x86-64 via Panama FFM / `gcc -O3`):** Compile verified `.gvm` bytecode directly to native binaries with raw `mmap` pointers.
* **Generational Slot-Pool Arenas & Free-Lists:** Reusable zero-GC pools for long-lived mutable collections with frequent deletions.
* **Bidirectional `.jless` → `.java` Calls:** Two-phase stub compilation allowing `.jless` to invoke regular Java methods across a marshaling boundary.
* **Structured Concurrency:** Scoped virtual threads (`StructuredTaskScope`) joining before parent `RESET`, plus flat byte-copy queues.
* **Extended Types:** `byte`, `char`, `short`, `float`, `byte[]`, `HashMap<String, V>`, and `String` slicing (`charAt`, `substring`).
