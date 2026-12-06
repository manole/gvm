# 06 — `.jless` JVM `.class` Backend, Automatic Scope Injection & HotSpot Benchmarks

GVM compiles zero-GC `.jless` source files directly into **standard JVM `.class` files (`0xCAFEBABE`)** that execute inside **HotSpot OpenJDK 22+/25** alongside regular garbage-collected `.java` classes—enabling file-by-file migration with **zero JVM heap allocation and zero GC pauses** inside migrated code.

---

## 1. Architecture: `.jless` → GVM → JVM `.class`

```text
src/main/jless/com/example/zerogc/*.jless
   │
   ▼  gvm.compiler.JlessCompiler (pure Java, zero external deps)
      1. Parser.java          -> AST with generics, records, sealed interfaces, GvmArena
      2. Monomorphizer.java   -> Concrete specialized structs & generic static methods
      3. Codegen.java         -> Inline layouts, region inference, dynamic multi-stack coloring
      4. Verifier.java        -> Load-time abstract-interpretation lifetime verification
      5. JvmClassEmitter.java -> Direct binary JVM .class bytecode + GvmManaged, toString(), SourceFile
   │
   ▼  build/classes/com/example/zerogc/*.class (+ optional --emit-stubs IDE .java stubs)
   │
   ▼  javac compiles src/main/java/**/*.java against build/classes/
   │
   ▼  gvm.compiler.GvmScopeOptimizer (JDK 25 java.lang.classfile bytecode pass)
      - Live-range escape analysis + inter-procedural borrow-safe helper synthesis (`helper$gvm`)
      - Fails the build on `@ZeroGc` escape violations with exact reason diagnostics
      - Non-escaping local collections -> scalar-replaced to (pooled GvmArena, long handle) + finally release (0 B heap)
      - Escaping collections -> kept on auto-growing Arena.ofAuto() off-heap slabs (zero manual close())
   │
   ▼  HotSpot OpenJDK 22+/25 runs .java & .jless together using gvm.runtime.{GvmRuntime, GvmArena, GvmManaged, ZeroGc}
```

### Key Codegen Optimizations in [`JvmClassEmitter.java`](../compiler/JvmClassEmitter.java)
* **Packed 64-Bit Refs as Plain JVM `long`s:** Every GVM `ref<r, T>` is a raw JVM `long` (`(stack_id << 56) | byte_offset`) — zero Java wrapper objects and zero GC tracing.
* **Emplace-at-Tip & Constructor Inlining (`Codegen.java`):** `list.add(new T(...))` emits `VEC_EMPLACE_STRUCT` and recursively inlines trivial field-initializing constructors directly onto the vector tip (zero temporary struct, zero zero-fill, zero `COPY_STRUCT`, zero per-iteration `MARK`/`RESET`).
* **Hoisted `DirectByteBuffer`s & Deferred Vector Length Flushes:** Each accessed region's off-heap `ByteBuffer` is hoisted into a JVM local variable at function entry (reloaded only for growable `fn.arenaRegion` slots—never fixed scratch stacks `S0..S31`). Using native-order `ByteBuffer.allocateDirect` avoids FFM's `ScopedMemoryAccess` / `VarHandle` IR expansion (~15 vs. ~250 C2 IR nodes/access), lets HotSpot C2 apply `int` Range Check Elimination with zero-mask `(int) ref` offsets, emits direct `ByteBuffer.getLong`/`getDouble` for `GET_FIELD` and `VEC_LEN`, and defers open-vector header length writes (`vecEmplaceStructNoFlush` / `vecPush*NoFlush`) until `vecClose` whenever no read observes the open vector.
* **Hoisted `vecLen` Registers & Self-Recursive `$fast` Entry Stubs:** For non-allocating functions, immutable `ArrayList` parameter lengths are hoisted once into CPU registers (`*Len` runtime helpers) so C2 avoids `RawPtr` aliasing reloads and hoists bounds checks out of loops; pure self-recursive non-allocating helpers (such as CLBG `itemCheck`) load `ByteBuffer` and `vecLen` once in an entry stub and pass them directly across all recursive calls (`_gvm$fn$fast`).
* **Compare-and-Branch & Indexed-Access Peephole Fusion:** Adjacent `EQ`/`NEQ`/`LT`/`LE`/`GT`/`GE` + `JMP_IF_FALSE` fuse into 4-byte `LCMP + IFxx` (1 branch instead of 3), and both `VEC_GET_ELEM_REF + GET_FIELD` and `VEC_GET_ELEM_REF + <val> + SET_FIELD` fuse into single `vecGetStructField*` / `vecSetStructField*` calls—shrinking bytecode into HotSpot C2's inlining budget.
* **Zero-Branch `$pooled` Bridges:** For compiler-verified local pooled arenas (`GvmScopeOptimizer`), `JvmClassEmitter` emits `<op>$pooled` bridges that skip `isAutoManaged`, `validateRef`, and `try/finally` `leave`.
* **Zero-Shuffle `invokestatic` Calls & Primitive `int` Region Maps:** `GvmRuntime`/`ByteBuffer` is always the *last* parameter (matching GVM's operand stack 1-to-1), and concrete Data Stack IDs (`r0, r1, ...`) are passed as primitive `int`s with zero array allocation.

---

## 2. `GvmRuntime`, Hybrid `GvmArena` & Automatic Scope Injection (`GvmScopeOptimizer`)

### Dynamic Virtual Stack Pool ([`GvmRuntime.java`](../runtime/GvmRuntime.java))
Each thread owns a `ThreadLocal<GvmRuntime>` managing up to **253 Data Stacks** (`stack_id` `0..252`; `0xFE` = shared `'static` string pool):
* **`S0..S31` (32 transient scratch stacks):** Lazily backed by native-order off-heap `DirectByteBuffer` slabs (`8 MiB` each, OS-paged on demand). First 2 pre-allocated for hot paths; functions opening > 8 concurrent lists automatically scale up to 32 stacks.
* **`S32..S251` (220 confined / pooled `GvmArena` slots):** Attached dynamically on `GvmArena.open()` or `GvmArena.acquirePooled()`, auto-growing 2× on demand (`64 KiB` initial default). Up to 16 warm pooled arenas (capped at `16 MiB` each via `MAX_RETAINED_POOLED_BYTES` so rare large spikes are immediately returned to the OS) are retained per thread for O(1) reuse (`sp = 0`) with **0 B JVM heap allocation** and **0 native `malloc`/`free`**.
* **`S252` (ephemeral `Arena.ofAuto()` mount slot):** Temporarily binds an escaping `GvmArena.openAuto()` (`16 KiB` initial, auto-growing 2×) for the duration of a single `.jless` call and unbinds on exit (`try/finally`), so `GvmRuntime` retains **zero strong references** — supporting **unlimited live instances** and **cross-thread handoff** with automatic JVM GC teardown.

### Zero-Boilerplate Automatic Memory Management ([`GvmManaged.java`](../runtime/GvmManaged.java) + [`ZeroGc.java`](../runtime/ZeroGc.java) + [`GvmScopeOptimizer.java`](../compiler/GvmScopeOptimizer.java))
Regular Java callers write completely idiomatic code — **no `GvmArena.open()`, no `close()`, no `long root`, no capacity guessing, and no `arena` parameter plumbing**:

```java
// Local non-escaping usage (even across helper calls!): GvmScopeOptimizer verifies @ZeroGc,
// synthesizes `populateTree$gvm`, and scalar-replaces `tree` -> pooled arena + finally release (0 B heap!)
@ZeroGc
static long query(long n, long queryKey) {
    JLRBTree tree = JLRBTree.create();
    populateTree(tree, n);           // rewritten to populateTree$gvm(GvmArena, long, long)
    tree.remove(oldKey);             // CLRS RB-delete + free-list slot reuse
    return tree.lookup(queryKey);
}

// Self-resizing JLHashMap (auto-rehashes 2x, backward-shift deletion with zero tombstones):
JLHashMap map = JLHashMap.create();
map.put(42L, 100L, 250L);
map.remove(42L);
```

| Lifetime of `.jless` Collection in `.java` | What Happens Automatically |
| :--- | :--- |
| **Local inside a method / lambda / loop / borrow-safe helper** | `GvmScopeOptimizer` scalar-replaces `JLRBTree` → `(GvmArena, long handle)`, synthesizes `helper$gvm` overloads, and injects `acquirePooled()` / `reset()` + `finally` `releasePooled()` (**0 B heap, 0 GC, O(1) teardown**, including `offHeapBytes()` & `toString()`) |
| **Escapes inside a `@ZeroGc` method or class** | Build fails loudly with `ZeroGcViolationException` identifying the exact collection and escape reason (e.g., `returned from method (ARETURN)`) |
| **Escapes in a regular method (return / field / collection / thread)** | Kept as a lightweight `GvmManaged` wrapper backed by `GvmArena.openAuto()` (`Arena.ofAuto()`) — all nodes off-heap, auto-growing slab, zero manual `close()` |
| **Explicit power-user control** | `try (GvmArena arena = GvmArena.open()) { long h = JLRBTree.create(arena); ... }` remains available with runtime use-after-close (`IllegalStateException`) and cross-arena (`IllegalArgumentException`) guards |

**Boundary Safety Invariants:**
* Calling any `.jless` method on a closed explicit `GvmArena` throws `IllegalStateException`.
* Passing an off-heap `long` handle created in `arenaA` to a method called with `arenaB` throws `IllegalArgumentException` (`arena.validateRef(handle)`).
* Confined/pooled bridge methods read `arena.enterRuntime()` directly (a plain `final` field load — zero `ThreadLocal.get()` overhead; `arena.leave(rt)` is a no-op eliminated by HotSpot C2).

---

## 3. Public Java Bridge Type Mapping

For every `static` method on the primary `.jless` class, `JvmClassEmitter` emits a matching `public static` Java method:

| `.jless` Parameter / Return Type | Emitted JVM Signature | Bridge Behavior |
| :--- | :--- | :--- |
| `long` / `int` | `long` (`J`) | Direct zero-cost pass |
| `double` | `double` (`D`) | Direct zero-cost pass |
| `boolean` | `boolean` (`Z`) | Direct `0L`/`1L` ↔ `boolean` conversion |
| `ArrayList<Long>` (non-arena method) | `long[]` (`[J`) | `MARK` → copy to/from Data Stack → `RESET` |
| `String` (non-arena method) | `String` | `MARK` → UTF-8 copy to/from Data Stack → `RESET` |
| `GvmArena` (first param) | `gvm.runtime.GvmArena` + arena-free `GvmManaged` factory/instance overload | Explicit static overload validates `!closed`; arena-free `create()` / `op()` auto-optimized by `GvmScopeOptimizer` |
| `ArrayList<T>` / `ValueClass` (in `GvmArena` method) | `long` (`J`) | Zero-copy 64-bit arena handle validated by `arena.validateRef(...)` |

Running `JlessCompiler` with `--emit-stubs <dir>` generates matching `.java` API stub files so IntelliJ IDEA and VS Code provide autocomplete and type checking in regular `.java` files without an IDE plugin.

---

## 4. Mixed `.java` + `.jless` Project Structure

See [`samples/mixed-java-jless/`](../../samples/mixed-java-jless/README.md) for a complete runnable project with `build.sh`, `build.gradle.kts`, and `pom.xml`:

```text
src/main/
├── jless/com/example/zerogc/   # Zero-GC .jless classes (compiled first by JlessCompiler)
└── java/com/example/app/       # Regular GC .java classes (compiled by javac against .jless .class output)
```

---

## 5. Comparison to the Classic Goose Model

| Dimension | Classic Goose Model | GVM / `.jless` |
| :--- | :--- | :--- |
| **Memory Discipline** | Multi-stack bump allocation, $O(1)$ `RESET`, flat pointer-free inline layouts | Identical core discipline |
| **Execution Target** | Native AOT machine code with raw OS `mmap` pointers | JVM `.class` bytecode over off-heap `DirectByteBuffer` slabs for gradual Java migration |
| **References** | Raw native pointers | Packed 64-bit `(stack_id << 56 \| offset)` handles |
| **Stack Pool** | Dynamic per-container virtual stacks | 32 lazy scratch stacks + 220 confined/pooled auto-growing `GvmArena` slots + ephemeral `S252` `Arena.ofAuto()` mount |
| **Verification** | Source-level compiler checking | Source checking + independent JVM-style **load-time bytecode verifier** |
| **Generics & Polymorphism** | Clean-slate language | Java `sealed interface` tagged unions + compile-time monomorphized generics |

---

## 6. HotSpot OpenJDK 25 Benchmark Results (`-Xmx128m`)

Measured via `./samples/mixed-java-jless/build.sh -Xmx128m` on **OpenJDK 25.0.5.1 64-Bit Server VM** using `ThreadMXBean` (thread CPU & exact heap bytes allocated), `OperatingSystemMXBean` (process CPU including background G1GC worker threads), and `GarbageCollectorMXBean` (GC count & pause ms). All pairs verify **identical checksums**:

| Benchmark | Implementation | Avg ms | P99 ms | ThrCPU ms | ProcCPU ms | JVM Heap | GCs (ms) | Off-Heap Peak |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **1. JLArrayList\<Point\>** (100k × 20) | **JLArrayList.jless** | **2.670** | **3.936** | **52.4** | **70.0** | **0 B** | **0 (0)** | 3.05 MB |
| | `java.util.ArrayList<Point>` | 4.963 | 11.713 | 56.5 | 160.0 | 154.13 MB | 19 (40) | — |
| **2. JLLinkedList\<Point\>** (100k × 20) | **JLLinkedList.jless** | **3.465** | **3.710** | 69.0 | **110.0** | **0 B** | **0 (0)** | 2.29 MB |
| | `java.util.LinkedList<Point>` | 9.092 | 19.651 | **53.7** | 340.0 | 106.81 MB | 16 (123) | — |
| **3. JLHashMap\<Long, Point\>** (50k × 20) | **JLHashMap.jless** | **12.112** | **19.128** | 239.5 | **490.0** | **0 B** | **0 (0)** | 3.05 MB |
| | `java.util.HashMap<L, Point>` | 17.810 | 40.562 | **143.5** | 590.0 | 145.80 MB | 25 (207) | — |
| **4. JLRBTree** (100k × 15) | **JLRBTree.jless** | **56.575** | **57.186** | **839.4** | **840.0** | **0 B** | **0 (0)** | 4.58 MB |
| | `java.util.TreeMap<Long, Long>` | 87.293 | 125.647 | 1,064.2 | 1,740.0 | 125.89 MB | 26 (231) | — |
| **5. Combined Pipeline** (all 4 × 15) | **All .jless (Zero-GC)** | **35.737** | **38.563** | 533.2 | **530.0** | **0 B** | **0 (0)** | 3.05 MB |
| | `All JDK Collections (GC)` | 39.662 | 56.353 | **492.7** | 730.0 | 228.71 MB | 35 (92) | — |
| **6. Auto-Scoped Stateful JLRBTree** (50k Java→`.jless` × 10, no `open()`/`root`) | **Auto-Scoped JLRBTree** | **29.232** | **29.449** | **291.1** | **300.0** | **0 B** | **0 (0)** | 2.29 MB |
| | `java.util.TreeMap<Long, Long>` | 40.016 | 54.078 | 318.1 | 510.0 | 41.96 MB | 17 (76) | — |
| **7. CLBG `binary-trees`** (`N=16 × 8`, G1GC) | **`JLBinaryTrees.jless`** | **178.269** | 197.183 | 1,421.0 | **1,420.0** | **0 B** | **0 (0)** | 6.00 MB |
| | `Java BinaryTrees (G1GC)` | 181.937 | **190.349** | **1,227.7** | 1,570.0 | 2,696.00 MB | 57 (187) | — |
| **8. CLBG `binary-trees`** (`N=16 × 8`, ZGC) | **`JLBinaryTrees.jless`** | 182.930 | 208.605 | 1,458.5 | **1,460.0** | **0 B** | **0 (0)** | 6.00 MB |
| | `Java BinaryTrees (ZGC)` | **167.746** | **172.122** | **1,306.6** | 2,030.0 | 3,594.67 MB | 359 (757) | — |
| **9. CLBG `n-body`** (`N=5M × 5`) | **`JLNBody.jless`** | 971.128 | 971.368 | 4,842.9 | 4,850.0 | **0 B** | **0 (0)** | 0.00 MB |
| | `Java NBody` | **733.958** | **739.497** | **3,660.0** | **3,690.0** | 0 B | 0 (0) | — |

### 6.1 CPU Analysis: Thread CPU (`ThrCPU`) vs. Total Process CPU (`ProcCPU`)

* **Wall & P99 Speedup:** `.jless` beats standard JDK collections on all 6 mixed suites (**1.11×–2.62× avg**, **1.46×–5.30× P99**) and beats G1GC Java on CLBG `binary-trees` wall time (**1.02×**)—all with **0 B JVM heap** and **0 GCs**.
* **Total Process CPU (`ProcCPU`):** Across all cores, `.jless` saves **17%–68% total process CPU** across all 6 mixed suites (e.g., **2.07× less CPU** on `JLRBTree`, **3.09× less CPU** on `JLLinkedList`), **1.11× less CPU** on G1GC CLBG `binary-trees`, and **1.39× less CPU** on ZGC CLBG `binary-trees` (`1,460 ms` vs `2,030 ms`).
* **Single-Thread CPU (`ThrCPU`):** Switching to `DirectByteBuffer`, deferred `vecClose` length flushes, hoisted `vecLen` registers, direct `ByteBuffer` loads, and `$fast` recursion enables **`JLArrayList` (`52.4` vs `56.5 ms`), `JLRBTree` (`839.4` vs `1,064.2 ms`), and `Auto-Scoped JLRBTree` (`291.1` vs `318.1 ms`) to beat JDK collections on single-thread `ThrCPU` as well**. On pure-math allocation-free `n-body`, `.jless` reaches **0.76×** of HotSpot's native `Body[]` loop (remaining gap from per-access `DirectByteBuffer` bounds checks vs. raw object field loads).
