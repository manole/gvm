# GVM / `.jless` — Goose-Model Zero-GC Virtual Machine & Java Compiler

GVM is a JVM-inspired stack-based bytecode virtual machine built around **Goose-style zero-GC memory management**, implemented as a **pure-Java `.jless` → JVM `.class` compiler** (`gvm.compiler.JlessCompiler`), **load-time bytecode & lifetime verifier** (`gvm.compiler.Verifier`), **escape-analysis scope optimizer** (`gvm.compiler.GvmScopeOptimizer`), and **off-heap `DirectByteBuffer` runtime** (`gvm.runtime.GvmRuntime`). Zero-GC `.jless` classes run directly on **HotSpot OpenJDK 22+/25** alongside regular GC `.java` classes with **0 bytes of JVM heap allocation and 0 GC pauses**.

* **Zero GC / Zero Heap:** No tracing collector, no reference counting, no `malloc`/`free`, and no GC pauses.
* **Dynamic Off-Heap Data Stacks & Automatic Memory Management:** Each thread owns a lazily-allocated pool of up to **32 transient scratch stacks** (`S0..S31`, `8 MiB` each), **220 confined/pooled `GvmArena` slots** (`S32..S251`), and an ephemeral **auto-GC mount slot** (`S252`) backed by native-order off-heap `DirectByteBuffer` slabs. Regular Java callers write idiomatic code (`JLRBTree t = JLRBTree.create();`) with **no `open()`/`close()` boilerplate**: `GvmScopeOptimizer` automatically scalar-replaces non-escaping locals onto pooled zero-GC arenas (`0 B` heap, $O(1)$ reset) and leaves escaping collections on GC-reclaimed off-heap arenas.
* **Inline Contiguous Layouts & Monomorphized Generics:** Value classes, `record`s, nested value classes, **user-defined generic classes & methods** (`Box<T>`, `ListNode<T>`, `MapSlot<K, V>`, `<T> reverse(...)`), `ArrayList<T>`, `String`s, flat `HashMap<Long, Long>`, and `sealed interface` tagged unions compile to flat raw bytes with zero object headers and zero heap boxing.
* **Load-Time Bytecode Verifier:** Static abstract-interpretation verifier ([`Verifier.java`](gvm/compiler/Verifier.java)) enforces structured `MARK`/`RESET` nesting, no dangling return references, outlives invariants, and stack-tip exclusivity before `.class` emission.
* **Gradual Migration on Real HotSpot JVM:** `.jless` files compile straight into standard JVM `.class` binaries (`0xCAFEBABE`) with auto-generated `public static` Java bridge methods and optional `.java` IDE stubs (`--emit-stubs`).

See [SPEC.md](gvm/SPEC.md) for the quick overview, or the detailed specification suite in [`spec/`](gvm/spec/):
* [`spec/01-memory-model.md`](gvm/spec/01-memory-model.md) — Off-heap Data Stacks, `GvmArena`, packed 64-bit refs, exact inline byte layouts, and zero-GC idioms
* [`spec/02-bytecode-isa.md`](gvm/spec/02-bytecode-isa.md) — Complete opcode reference table (including `VEC_RESUME_*`, `VEC_EMPLACE_STRUCT`, `FSQRT`) and `.gvm` v2 binary wire format
* [`spec/03-verifier.md`](gvm/spec/03-verifier.md) — Abstract domain, dataflow join rules, formal safety invariants, and rejected counterexamples
* [`spec/04-java-compiler.md`](gvm/spec/04-java-compiler.md) — Monomorphization, region inference, multi-stack coloring, `.jless` feature translation, and roadmap
* [`spec/05-java-limitations-and-examples.md`](gvm/spec/05-java-limitations-and-examples.md) — Zero-GC architectural & compiler limits, rejected vs. valid `.jless` examples, and `.class` distribution tradeoffs
* [`spec/06-jvm-interop-and-jless.md`](gvm/spec/06-jvm-interop-and-jless.md) — Pure-Java `.jless` → `.class` backend, `GvmRuntime`/`GvmArena`, mixed Gradle/Maven builds, Goose comparison, and HotSpot benchmarks

---

## Quick Start

Requires **OpenJDK 25** (for the pure-Java `.jless` compiler, `GvmScopeOptimizer`, and HotSpot JVM execution) and **Python 3.10+** (only to drive the `unittest` runner):

```bash
# 1. Build & run the mixed packaged .java + .jless sample & CPU/memory benchmarks on HotSpot JVM
./samples/mixed-java-jless/build.sh
./samples/mixed-java-jless/build.sh -Xmx128m

# 2. Build & run the CLBG (binary-trees & n-body) benchmarks under both G1GC and ZGC (-Xmx128m)
./samples/clbg/build.sh

# 3. Run the full end-to-end test suite (pure-Java JlessCompiler, Verifier, GvmScopeOptimizer & HotSpot JVM)
python3 -m unittest discover -s gvm/tests -v
```

---

## Supported `.jless` / Java Features (v0.2)

* **Types & Math:** `long`/`int` (`i64`), `double` (`f64`), `boolean`, `Math.sqrt` (`FSQRT`), `String` (`'static` literals + Data Stack `+`, `.length()`, `.equals()`), `ArrayList<T>` / `List<T>`, `HashMap<Long, Long>` / `Map<Long, Long>`, `GvmArena`, `var`.
* **User-Defined Generics (Compile-Time Monomorphization):** Generic value classes & records (`class Box<T>`, `record Pair<A, B>`, `class ListNode<T>`, `class MapSlot<K, V>`), nested generics (`ArrayList<ListNode<Point>>`), diamond constructors (`new ListNode<>(...)`), and generic static methods with automatic type inference (`static <T> ArrayList<T> reverse(ArrayList<T> src)`).
* **Automatic Zero-GC Interop (`GvmManaged`, `@ZeroGc` & `GvmScopeOptimizer`):** Stateful `.jless` collections (`JLRBTree`, `JLHashMap`) expose completely idiomatic Java APIs with **no `open()`, no `close()`, no `long root`, and no upfront capacity guessing** (`JLRBTree.create()`, `tree.insert(k, v)`, `tree.remove(k)` with free-list slot reuse; `JLHashMap.create()`, auto-rehashing 2× + backward-shift deletion with zero tombstones). `GvmScopeOptimizer` (built on JDK 25 `java.lang.classfile`) performs live-range escape analysis and **inter-procedural borrow-safe helper rewriting** (`helper$gvm`), scalar-replacing non-escaping locals onto pooled zero-GC arenas (`0 B` JVM heap, 16 MiB retention cap, deterministic `finally` release), failing the build on any `@ZeroGc` violation, and leaving non-`@ZeroGc` escaping instances on GC-reclaimed off-heap arenas.
* **Value Classes, Records & Sealed Interfaces:** Flat inline value classes, `record` declarations, nested inline value classes, constructors, static & instance methods (`this`), and `sealed interface ... permits ...` lowered to inline tagged unions.
* **Control Flow:** `if`/`else`, `for` (classic & enhanced `for (T v : list)`), `while`, `switch`/`case`/`default` (`:` and `->`), `break`/`continue`, `try`/`finally` (deterministic cleanup before `RESET`), primitive casts `(double)`/`(long)`/`(int)`.
* **Zero-GC Safety Checks:** Statically rejects inner-scope reference escapes, recursive or collection fields inside value classes, and invalid `ArrayList.add` tip aliasing.

---

## HotSpot OpenJDK 25 Benchmark Snapshot (`-Xmx128m`)

### 1. Mixed Java + `.jless` Collections (`./samples/mixed-java-jless/build.sh -Xmx128m`)

| Workload | `.jless` Avg / P99 | JDK Avg / P99 | `.jless` ThrCPU / ProcCPU | JDK ThrCPU / ProcCPU | `.jless` Heap / GCs | JDK Heap / GCs |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| **JLArrayList\<Point\>** (100k × 20) | **2.67 / 3.94 ms** | 4.96 / 11.71 ms | **52.4 / 70 ms** | 56.5 / 160 ms | **0 B / 0** | 154.13 MB / 19 |
| **JLLinkedList\<Point\>** (100k × 20) | **3.47 / 3.71 ms** | 9.09 / 19.65 ms | 69.0 / **110 ms** | **53.7** / 340 ms | **0 B / 0** | 106.81 MB / 16 |
| **JLHashMap\<Long, Point\>** (50k × 20) | **12.11 / 19.13 ms** | 17.81 / 40.56 ms | 239.5 / **490 ms** | **143.5** / 590 ms | **0 B / 0** | 145.80 MB / 25 |
| **JLRBTree** (100k × 15) | **56.58 / 57.19 ms** | 87.29 / 125.65 ms | **839.4 / 840 ms** | 1,064.2 / 1,740 ms | **0 B / 0** | 125.89 MB / 26 |
| **Combined Pipeline** (all 4 × 15) | **35.74 / 38.56 ms** | 39.66 / 56.35 ms | 533.2 / **530 ms** | **492.7** / 730 ms | **0 B / 0** | 228.71 MB / 35 |
| **Auto-Scoped Stateful JLRBTree** (50k × 10) | **29.23 / 29.45 ms** | 40.02 / 54.08 ms | **291.1 / 300 ms** | 318.1 / 510 ms | **0 B / 0** | 41.96 MB / 17 |

### 2. Computer Language Benchmarks Game — CLBG (`./samples/clbg/build.sh`, `-Xmx128m`)

| Benchmark | Implementation | Avg ms | P99 ms | ProcCPU ms | JVM Heap | GCs (GC ms) |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: |
| **`binary-trees`** (`N=16 × 8`, G1GC) | **`JLBinaryTrees.jless`** | **178.3** | 197.2 | **1,420** | **0 B** | **0 (0 ms)** |
| | `Java BinaryTrees (G1GC)` | 181.9 | **190.3** | 1,570 | 2,696 MB | 57 (187 ms) |
| **`binary-trees`** (`N=16 × 8`, ZGC) | **`JLBinaryTrees.jless`** | 182.9 | 208.6 | **1,460** | **0 B** | **0 (0 ms)** |
| | `Java BinaryTrees (ZGC)` | **167.7** | **172.1** | 2,030 | 3,595 MB | 359 (757 ms) |
| **`n-body`** (`N=5M × 5`) | **`JLNBody.jless`** | 971.1 | 971.4 | 4,850 | **0 B** | **0 (0 ms)** |
| | `Java NBody` | **734.0** | **739.5** | **3,690** | 0 B | 0 (0 ms) |

> **Compiler & runtime highlights:** Native-order `DirectByteBuffer` off-heap slabs, emplace-at-tip (`VEC_EMPLACE_STRUCT`) with deferred `vecClose` length flushes, hoisted `ByteBuffer` & `vecLen` registers, direct `ByteBuffer` field/length loads, self-recursive `$fast` entry stubs, compare-and-branch fusion, and zero-branch `$pooled` bridges let `.jless` beat JDK collections on **wall time, P99, process CPU, and even single-thread `ThrCPU`** (`JLArrayList`, `JLRBTree`, `Auto-Scoped JLRBTree`) and beat G1GC Java on CLBG `binary-trees` wall time and process CPU (`1.39×` less process CPU than ZGC) with **0 B JVM heap and 0 GCs** (see [`spec/06-jvm-interop-and-jless.md`](gvm/spec/06-jvm-interop-and-jless.md)).

---

## Repository Layout

| File / Directory | Description |
| :--- | :--- |
| [`gvm/SPEC.md`](gvm/SPEC.md) | Formal GVM v0.2 specification (memory model, ISA, verifier rules) |
| [`gvm/spec/`](gvm/spec/) | Detailed multi-part architecture, ISA, verifier, compiler & JVM interop specs |
| [`gvm/compiler/`](gvm/compiler/JlessCompiler.java) | Pure-Java `.jless` → GVM → `.class` compiler (`Bytecode`, `Parser`, `Monomorphizer`, `Codegen`, `Verifier`, `JvmClassEmitter`, `JlessCompiler`, `GvmScopeOptimizer`) |
| [`gvm/runtime/`](gvm/runtime/GvmRuntime.java) | Off-heap `DirectByteBuffer` Data Stack runtime (`GvmRuntime.java`), auto-growing pooled/auto `GvmArena.java`, `GvmManaged.java`, and `@ZeroGc` (`ZeroGc.java`) |
| [`samples/mixed-java-jless/`](samples/mixed-java-jless/README.md) | Packaged mixed `.java` + `.jless` sample app (`JLArrayList`, `JLLinkedList`, `JLHashMap`, `JLRBTree`, `FastStats`, `App.java`, Gradle/Maven/`build.sh`) |
| [`samples/clbg/`](samples/clbg/README.md) | Official-checksum CLBG `binary-trees` & `n-body` benchmarks comparing `.jless` against Java G1GC & ZGC |
| [`gvm/tests/test_gvm.py`](gvm/tests/test_gvm.py) | End-to-end test suite driving the pure-Java `JlessCompiler`, `Verifier`, `GvmScopeOptimizer`, `GvmArena`, and HotSpot execution |
