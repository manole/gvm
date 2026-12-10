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

* **Types & Math:** Native 32-bit `int` (`i32` with `IINC` & `IF_ICMPxx` fusion for C2 range-check elimination), `long` (`i64`), `double` (`f64`), `boolean`, bitwise & shift operators (`&`, `|`, `^`, `<<`, `>>`, `>>>`), `Math.sqrt`/`sin`/`cos`/`abs`, `String` (`'static` literals + Data Stack `+`, `.length()`, `.equals()`), `ArrayList<T>` / `List<T>`, `HashMap<Long, Long>` / `Map<Long, Long>`, `GvmArena`, `var`.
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
| **JLArrayList\<Point\>** (100k × 20) | **1.26 / 2.88 ms** | 2.17 / 7.23 ms | **24.1 / 40 ms** | 29.2 / 50 ms | **0 B / 0** | 154.13 MB / 6 |
| **JLLinkedList\<Point\>** (100k × 20) | **1.29 / 3.48 ms** | 3.64 / 13.56 ms | 25.8 / **50 ms** | **25.4** / 130 ms | **0 B / 0** | 106.81 MB / 11 |
| **JLHashMap\<Long, Point\>** (50k × 20) | **4.05 / 4.43 ms** | 7.60 / 19.73 ms | 80.8 / **150 ms** | **69.1** / 250 ms | **0 B / 0** | 145.80 MB / 18 |
| **JLRBTree** (100k × 15) | **15.40 / 15.54 ms** | 21.05 / 32.08 ms | 230.4 / **230 ms** | **226.4** / 460 ms | **0 B / 0** | 125.89 MB / 17 |
| **Combined Pipeline** (all 4 × 15) | **9.56 / 9.63 ms** | 11.50 / 17.27 ms | 142.9 / **140 ms** | **126.9** / 240 ms | **0 B / 0** | 228.71 MB / 32 |
| **Auto-Scoped Stateful JLRBTree** (50k × 10) | **7.97 / 8.19 ms** | 8.51 / 16.51 ms | 79.4 / **80 ms** | **68.4** / 100 ms | **0 B / 0** | 41.96 MB / 6 |

### 2. Computer Language Benchmarks Game — CLBG (`./samples/clbg/build.sh`, `-Xmx128m`)

| Benchmark | Implementation | Avg ms | P99 ms | ProcCPU ms | JVM Heap | GCs (GC ms) |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: |
| **`binary-trees`** (`N=16 × 8`, G1GC) | **`JLBinaryTrees.jless`** | **53.1** | **54.4** | **410** | **0 B** | **0 (0 ms)** |
| | `Java BinaryTrees (G1GC)` | 58.8 | 62.9 | 520 | 2,696 MB | 56 (78 ms) |
| **`binary-trees`** (`N=16 × 8`, ZGC) | **`JLBinaryTrees.jless`** | **53.5** | **55.4** | **430** | **0 B** | **0 (0 ms)** |
| | `Java BinaryTrees (ZGC)` | 57.1 | 60.6 | 780 | 3,595 MB | 406 (394 ms) |
| **`n-body`** (`N=5M × 5`, ZGC) | **`JLNBody.jless`** | 232.7 | 286.4 | 1,170 | **0 B** | **0 (0 ms)** |
| | `Java NBody` | **192.7** | **199.6** | **980** | 0 B | 0 (0 ms) |

### 3. NIST SciMark 2.0 & L3 Limit Order Book

* **NIST SciMark 2.0** ([`samples/scimark/`](samples/scimark/README.md)): Small Composite **3,238.5 MFLOPS** (`0.74×`, beating Java on FFT **1.29×** & SOR **1.18×**, LU **5,974.5 MFLOPS**), Large Composite **2,979.0 MFLOPS** (`0.54×`, beating Java on FFT **1.35×** & SOR **1.04×**, LU **6,726.1 MFLOPS**), **0 B** JVM heap (vs 46.23 MB Java).
* **L3 Limit Order Book** ([`samples/orderbook/`](samples/orderbook/README.md)): **17.09M ops/s** (G1GC, P50 **0.075 µs**, P99 **0.255 µs**, Max **129.7 µs** vs 1,483 µs, 0 GCs) and **15.97M ops/s** (ZGC, **1.65×** less ProcCPU, **1.82×** faster P99.9, **3.86×** lower Max spike, 0 GCs vs 94), **9.43 MB** off-heap peak, **0 B** JVM heap.

> **Compiler & runtime highlights:** Automatic 3-stage GVM-IR counted-loop specialization (`LoopOptimizer`: static in-place constant-bounded `I32` loops, single-branch bitmask range guards, loop-carried index narrowing, and exact `I64` fallback — all re-verified by `Verifier`), native 32-bit `I32` ops (`IINC` + `IF_ICMPxx` + `Integer.compareUnsigned` with explicit `athrow` for HotSpot C2 range-check elimination), bitwise & shift ops, direct short-circuit conditional branching (`&&`/`||`/`!`), power-of-2 modulo fast path (`remI64`), native-order `DirectByteBuffer` off-heap slabs, emplace-at-tip (`VEC_EMPLACE_STRUCT`) with lazy `vecFlushLen`, hoisted `ByteBuffer` & `int vecLen` registers (including across allocating functions), generalized `$fast` pure-helper ABI, and direct `pooledSegment()` `$pooled` bridges (see [`spec/06-jvm-interop-and-jless.md`](gvm/spec/06-jvm-interop-and-jless.md)).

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
