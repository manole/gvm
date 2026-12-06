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
      5. JvmClassEmitter.java -> Direct binary JVM .class bytecode + GvmManaged & GvmArena bridges
   │
   ▼  build/classes/com/example/zerogc/*.class (+ optional --emit-stubs IDE .java stubs)
   │
   ▼  javac compiles src/main/java/**/*.java against build/classes/
   │
   ▼  gvm.compiler.GvmScopeOptimizer (JDK 25 java.lang.classfile bytecode pass)
      - Non-escaping local collections -> scalar-replaced to (pooled GvmArena, long handle) + finally release (0 B heap)
      - Escaping collections -> kept on auto-growing Arena.ofAuto() off-heap slabs (zero manual close())
   │
   ▼  HotSpot OpenJDK 22+/25 runs .java & .jless together using gvm.runtime.{GvmRuntime, GvmArena, GvmManaged}
```

### Key Codegen Choices in [`JvmClassEmitter.java`](../compiler/JvmClassEmitter.java)
* **Packed 64-Bit Refs as Plain JVM `long`s:** Every GVM `ref<r, T>` is a raw JVM `long` (`(stack_id << 56) | byte_offset`) — zero Java wrapper objects and zero GC tracing.
* **Zero-Shuffle `invokestatic` Runtime Calls:** Every `GvmRuntime` helper takes `GvmRuntime rt` as its *last* parameter, matching GVM's operand stack order 1-to-1 with zero stack shuffling and full HotSpot C2 inlining.
* **Region Maps as Primitive `int` Parameters:** Concrete Data Stack IDs (`r0, r1, ...`) are passed as JVM `int` arguments—zero array allocation on `INVOKE`.
* **Peephole Fusion:** Adjacent `VEC_GET_ELEM_REF + GET_FIELD` instructions fuse into a single `GvmRuntime.vecGetStructField(...)` call, halving stack-table lookups on hot arena traversals (e.g., Red-Black Tree rotations and lookups).

---

## 2. `GvmRuntime`, Hybrid `GvmArena` & Automatic Scope Injection (`GvmScopeOptimizer`)

### Dynamic Virtual Stack Pool ([`GvmRuntime.java`](../runtime/GvmRuntime.java))
Each thread owns a `ThreadLocal<GvmRuntime>` managing up to **253 Data Stacks** (`stack_id` `0..252`; `0xFE` = shared `'static` string pool):
* **`S0..S31` (32 transient scratch stacks):** Lazily backed by confined off-heap `MemorySegment`s (`64 MiB` each, OS-paged on demand). First 4 pre-allocated for hot paths; functions opening > 8 concurrent lists automatically scale up to 32 stacks.
* **`S32..S251` (220 confined / pooled `GvmArena` slots):** Attached dynamically on `GvmArena.open()` or `GvmArena.acquirePooled()`, auto-growing 2× on demand (`64 KiB` initial default). Up to 16 warm pooled arenas are retained per thread for O(1) reuse (`sp = 0`) with **0 B JVM heap allocation** and **0 native `malloc`/`free`**.
* **`S252` (ephemeral `Arena.ofAuto()` mount slot):** Temporarily binds an escaping `GvmArena.openAuto()` (`16 KiB` initial, auto-growing 2×) for the duration of a single `.jless` call and unbinds on exit (`try/finally`), so `GvmRuntime` retains **zero strong references** — supporting **unlimited live instances** and **cross-thread handoff** with automatic JVM GC teardown.

### Zero-Boilerplate Automatic Memory Management ([`GvmManaged.java`](../runtime/GvmManaged.java) + [`GvmScopeOptimizer.java`](../compiler/GvmScopeOptimizer.java))
Regular Java callers write completely idiomatic code — **no `GvmArena.open()`, no `close()`, no capacity guessing, and no `arena` parameter plumbing**:

```java
// Local non-escaping usage: GvmScopeOptimizer scalar-replaces `tree` -> pooled arena + finally release (0 B heap!)
RBTree tree = RBTree.create();
long root = -1;
for (long i = 0; i < 50_000; i++) {
    root = tree.insert(root, key, val);
}
long v = tree.lookup(root, queryKey);

// Escaping usage (returned across methods, stored in fields/Lists, or handed to another thread):
// GvmScopeOptimizer leaves it on Arena.ofAuto() — 100% of nodes stay off-heap and GC frees the slab automatically!
```

| Lifetime of `.jless` Collection in `.java` | What Happens Automatically |
| :--- | :--- |
| **Local inside a method / lambda / loop** | `GvmScopeOptimizer` scalar-replaces `RBTree` → `(GvmArena, long handle)`, injects `acquirePooled()` / `reset()` + `finally` `releasePooled()` (**0 B heap, 0 GC, O(1) teardown**) |
| **Escapes via return / field / collection / thread** | Kept as a lightweight `GvmManaged` wrapper backed by `GvmArena.openAuto()` (`Arena.ofAuto()`) — all nodes off-heap, auto-growing slab, zero manual `close()` |
| **Explicit power-user control** | `try (GvmArena arena = GvmArena.open()) { long h = RBTree.create(arena); ... }` remains available with runtime use-after-close (`IllegalStateException`) and cross-arena (`IllegalArgumentException`) guards |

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
| **1. ArrayList\<Point\>** (100k × 20) | **ArrayList.jless** | **1.976** | **2.334** | 39.4 | **40.0** | **0 B** | **0 (0)** | 3.05 MB |
| | `java.util.ArrayList<Point>` | 2.096 | 7.979 | 22.8 | 60.0 | 154.13 MB | 12 (20) | — |
| **2. LinkedList\<Point\>** (100k × 20) | **LinkedList.jless** | 3.627 | **4.092** | 72.4 | **130.0** | **0 B** | **0 (0)** | 2.29 MB |
| | `java.util.LinkedList<Point>` | 3.505 | 12.550 | 23.2 | 140.0 | 106.81 MB | 14 (46) | — |
| **3. HashMap\<Long, Point\>** (50k × 20) | **HashMap.jless** | **5.270** | **5.831** | 105.1 | **110.0** | **0 B** | **0 (0)** | 3.05 MB |
| | `java.util.HashMap<L, Point>` | 7.026 | 20.090 | 36.1 | 270.0 | 145.80 MB | 24 (102) | — |
| **4. Red-Black Tree** (100k × 15) | **RBTree.jless** | **17.999** | **18.710** | 269.5 | **270.0** | **0 B** | **0 (0)** | 4.58 MB |
| | `java.util.TreeMap<Long, Long>` | 20.450 | 29.251 | 221.0 | 450.0 | 125.89 MB | 18 (84) | — |
| **5. Combined Pipeline** (all 4 × 15) | **All .jless (Zero-GC)** | 14.412 | **14.713** | 215.7 | **220.0** | **0 B** | **0 (0)** | 3.05 MB |
| | `All JDK Collections (GC)` | 14.014 | 25.592 | 146.9 | 310.0 | 228.71 MB | 36 (60) | — |
| **6. Auto-Scoped Stateful RBTree** (50k Java→`.jless` calls × 10, no `open()`/`close()`) | **Auto-Scoped RBTree** | **9.724** | **10.679** | 97.1 | **130.0** | **0 B** | **0 (0)** | 2.29 MB |
| | `java.util.TreeMap<Long, Long>` | 11.481 | 20.101 | 83.6 | 160.0 | 41.96 MB | 10 (30) | — |
