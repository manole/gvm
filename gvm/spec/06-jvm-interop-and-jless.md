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
* **Hoisted `MemorySegment`s & Aligned Layouts:** Each accessed region's `MemorySegment` is hoisted into a JVM local variable at function entry (reloaded only after allocating opcodes/callees), and `GvmRuntime` uses aligned `ValueLayout.JAVA_LONG`/`JAVA_DOUBLE` via `*Seg` helpers—eliminating `rt.stacks[sid]` array reloads inside hot loops so HotSpot C2 hoists FFM liveness/bounds checks.
* **Compare-and-Branch & Indexed-Access Peephole Fusion:** Adjacent `EQ`/`NEQ`/`LT`/`LE`/`GT`/`GE` + `JMP_IF_FALSE` fuse into 4-byte `LCMP + IFxx` (1 branch instead of 3), and both `VEC_GET_ELEM_REF + GET_FIELD` and `VEC_GET_ELEM_REF + <val> + SET_FIELD` fuse into single `vecGetStructFieldSeg` / `vecSetStructFieldSeg` calls—shrinking bytecode into HotSpot C2's inlining budget.
* **Zero-Branch `$pooled` Bridges:** For compiler-verified local pooled arenas (`GvmScopeOptimizer`), `JvmClassEmitter` emits `<op>$pooled` bridges that skip `isAutoManaged`, `validateRef`, and `try/finally` `leave`.
* **Zero-Shuffle `invokestatic` Calls & Primitive `int` Region Maps:** `GvmRuntime`/`MemorySegment` is always the *last* parameter (matching GVM's operand stack 1-to-1), and concrete Data Stack IDs (`r0, r1, ...`) are passed as primitive `int`s with zero array allocation.

---

## 2. `GvmRuntime`, Hybrid `GvmArena` & Automatic Scope Injection (`GvmScopeOptimizer`)

### Dynamic Virtual Stack Pool ([`GvmRuntime.java`](../runtime/GvmRuntime.java))
Each thread owns a `ThreadLocal<GvmRuntime>` managing up to **253 Data Stacks** (`stack_id` `0..252`; `0xFE` = shared `'static` string pool):
* **`S0..S31` (32 transient scratch stacks):** Lazily backed by confined off-heap `MemorySegment`s (`64 MiB` each, OS-paged on demand). First 4 pre-allocated for hot paths; functions opening > 8 concurrent lists automatically scale up to 32 stacks.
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
| **Execution Target** | Native AOT machine code with raw OS `mmap` pointers | JVM `.class` bytecode over off-heap `MemorySegment` for gradual Java migration |
| **References** | Raw native pointers | Packed 64-bit `(stack_id << 56 \| offset)` handles |
| **Stack Pool** | Dynamic per-container virtual stacks | 32 lazy scratch stacks + 220 confined/pooled auto-growing `GvmArena` slots + ephemeral `S252` `Arena.ofAuto()` mount |
| **Verification** | Source-level compiler checking | Source checking + independent JVM-style **load-time bytecode verifier** |
| **Generics & Polymorphism** | Clean-slate language | Java `sealed interface` tagged unions + compile-time monomorphized generics |

---

## 6. HotSpot OpenJDK 25 Benchmark Results (`-Xmx128m`)

Measured via `./samples/mixed-java-jless/build.sh -Xmx128m` on **OpenJDK 25.0.5.1 64-Bit Server VM** using `ThreadMXBean` (thread CPU & exact heap bytes allocated), `OperatingSystemMXBean` (process CPU including background G1GC worker threads), and `GarbageCollectorMXBean` (GC count & pause ms). All pairs verify **identical checksums**:

| Benchmark | Implementation | Avg ms | P99 ms | ThrCPU ms | ProcCPU ms | JVM Heap | GCs (ms) | Off-Heap Peak |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **1. JLArrayList\<Point\>** (100k × 20) | **JLArrayList.jless** | **1.541** | **1.802** | 30.8 | **40.0** | **0 B** | **0 (0)** | 3.05 MB |
| | `java.util.ArrayList<Point>` | 2.629 | 8.521 | **19.8** | 90.0 | 154.13 MB | 14 (31) | — |
| **2. JLLinkedList\<Point\>** (100k × 20) | **JLLinkedList.jless** | **1.963** | **2.607** | 39.2 | **80.0** | **0 B** | **0 (0)** | 2.29 MB |
| | `java.util.LinkedList<Point>` | 3.451 | 14.350 | **24.6** | 120.0 | 106.81 MB | 12 (44) | — |
| **3. JLHashMap\<Long, Point\>** (50k × 20) | **JLHashMap.jless** | **3.592** | **6.783** | 71.7 | **110.0** | **0 B** | **0 (0)** | 3.05 MB |
| | `java.util.HashMap<L, Point>` | 7.289 | 21.308 | **44.6** | 260.0 | 145.80 MB | 21 (98) | — |
| **4. JLRBTree** (100k × 15) | **JLRBTree.jless** | **18.625** | **19.538** | 278.7 | **280.0** | **0 B** | **0 (0)** | 4.58 MB |
| | `java.util.TreeMap<Long, Long>` | 23.173 | 34.322 | **249.9** | 490.0 | 125.89 MB | 17 (94) | — |
| **5. Combined Pipeline** (all 4 × 15) | **All .jless (Zero-GC)** | 12.546 | **14.052** | 187.7 | **200.0** | **0 B** | **0 (0)** | 3.05 MB |
| | `All JDK Collections (GC)` | **11.996** | 18.211 | **150.1** | 210.0 | 228.71 MB | 19 (27) | — |
| **6. Auto-Scoped Stateful JLRBTree** (50k Java→`.jless` × 10, no `open()`/`root`) | **Auto-Scoped JLRBTree** | 9.357 | **10.318** | 93.4 | 140.0 | **0 B** | **0 (0)** | 2.29 MB |
| | `java.util.TreeMap<Long, Long>` | **8.850** | 13.959 | **71.2** | **100.0** | 41.96 MB | 7 (17) | — |

### 6.1 CPU Analysis: Thread CPU (`ThrCPU`) vs. Total Process CPU (`ProcCPU`)

* **Wall & P99 Speedup:** `.jless` beats standard JDK collections by **1.71× avg / 4.73× P99** (`ArrayList`), **1.76× avg / 5.51× P99** (`LinkedList`), **2.03× avg / 3.14× P99** (`HashMap`), **1.24× avg / 1.76× P99** (`RBTree`), and **1.35× P99** on auto-scoped Java→`.jless` calls (Suite 6)—all with **0 B JVM heap** and **0 GCs**.
* **Total Process CPU (`ProcCPU`):** Across all cores, `.jless` saves **56% (`ArrayList`)**, **33% (`LinkedList`)**, **58% (`HashMap`, 2.36× less CPU)**, and **43% (`RBTree`, 1.75× less CPU)** total CPU compared to JDK, because G1GC burns `60–240 ms` of extra multi-core CPU in background collector threads.
* **Single-Thread CPU (`ThrCPU`):** Emplace-at-tip, `MemorySegment` hoisting, compare-and-branch fusion, and `$pooled` bridges cut `.jless` `ThrCPU` by **24%–54%** across suites (bringing `RBTree` within 1.11× and `Auto-Scoped RBTree` within 1.31× of HotSpot's native object-pointer field loads). The remaining gap comes from per-index vector bounds checks and FFM `MemorySegment` access overhead compared to raw native pointers (addressable via a future native AOT backend).
