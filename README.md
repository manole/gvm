# GVM / `.jless` — Goose-Model Zero-GC Virtual Machine & Java Compiler

GVM is a JVM-inspired stack-based bytecode virtual machine built around **Goose-style zero-GC memory management**, paired with a **pure-Java `.jless` → JVM `.class` compiler** (`gvm.compiler.JlessCompiler`) and a Python reference VM. Zero-GC `.jless` classes run directly on **HotSpot OpenJDK 22+/25** alongside regular GC `.java` classes with **0 bytes of JVM heap allocation and 0 GC pauses**.

* **Zero GC / Zero Heap:** No tracing collector, no reference counting, no `malloc`/`free`, and no GC pauses.
* **Dynamic Virtual-Memory Data Stacks & Automatic Memory Management:** Each thread owns a lazily-allocated pool of up to **32 transient scratch stacks** (`S0..S31`), **220 confined/pooled `GvmArena` slots** (`S32..S251`), and an ephemeral **`Arena.ofAuto()` mount slot** (`S252`) backed by auto-growing off-heap `MemorySegment`s. Regular Java callers write idiomatic code (`RBTree t = RBTree.create();`) with **no `open()`/`close()` boilerplate**: `GvmScopeOptimizer` automatically scalar-replaces non-escaping locals onto pooled zero-GC arenas (`0 B` heap, $O(1)$ reset) and leaves escaping collections on GC-managed off-heap `Arena.ofAuto()`.
* **Inline Contiguous Layouts & Monomorphized Generics:** Value classes, `record`s, nested value classes, **user-defined generic classes & methods** (`Box<T>`, `ListNode<T>`, `MapSlot<K, V>`, `<T> reverse(...)`), `ArrayList<T>`, `String`s, flat `HashMap<Long, Long>`, and `sealed interface` tagged unions compile to flat raw bytes with zero object headers and zero heap boxing.
* **Load-Time Bytecode Verifier:** Static abstract-interpretation verifier enforces structured `MARK`/`RESET` nesting, no dangling return references, outlives invariants, and stack-tip exclusivity before execution or `.class` emission.
* **Gradual Migration on Real HotSpot JVM:** `.jless` files compile straight into standard JVM `.class` binaries (`0xCAFEBABE`) with auto-generated `public static` Java bridge methods and optional `.java` IDE stubs (`--emit-stubs`).

See [SPEC.md](gvm/SPEC.md) for the quick overview, or the detailed specification suite in [`spec/`](gvm/spec/):
* [`spec/01-memory-model.md`](gvm/spec/01-memory-model.md) — Off-heap Data Stacks, `GvmArena`, packed 64-bit refs, exact inline byte layouts, and zero-GC idioms
* [`spec/02-bytecode-isa.md`](gvm/spec/02-bytecode-isa.md) — Complete opcode reference table (including `VEC_RESUME_*`) and `.gvm` v2 binary wire format
* [`spec/03-verifier.md`](gvm/spec/03-verifier.md) — Abstract domain, dataflow join rules, formal safety invariants, and rejected counterexamples
* [`spec/04-java-compiler.md`](gvm/spec/04-java-compiler.md) — Monomorphization, region inference, multi-stack coloring, `.jless` feature translation, and roadmap
* [`spec/05-java-limitations-and-examples.md`](gvm/spec/05-java-limitations-and-examples.md) — Zero-GC architectural & compiler limits, rejected vs. valid `.jless` examples, and `.class` distribution tradeoffs
* [`spec/06-jvm-interop-and-jless.md`](gvm/spec/06-jvm-interop-and-jless.md) — Pure-Java `.jless` → `.class` backend, `GvmRuntime`/`GvmArena`, mixed Gradle/Maven builds, Goose comparison, and HotSpot benchmarks

---

## Quick Start

Requires **OpenJDK 22+/25** (for the pure-Java `.jless` compiler & HotSpot JVM interop) and/or **Python 3.10+** (for the reference VM & test suite, no external dependencies):

```bash
# 1. Build & run the mixed packaged .java + .jless sample & CPU/memory benchmarks on HotSpot JVM
./samples/mixed-java-jless/build.sh
./samples/mixed-java-jless/build.sh -Xmx128m

# 2. Run the Python reference VM on bundled examples
python3 -m gvm.cli gvm/examples/Demo.java --stats
python3 -m gvm.cli gvm/examples/RBTree.java --stats
python3 -m gvm.cli gvm/examples/Demo.java --disasm

# 3. Emit a standalone .gvm binary and run it directly
python3 -m gvm.cli gvm/examples/RBTree.java --emit /tmp/rbtree.gvm
python3 -m gvm.cli /tmp/rbtree.gvm --stats

# 4. Run the full test suite (22 tests: Python VM, verifier, pure-Java JlessCompiler, GvmScopeOptimizer & HotSpot JVM interop)
python3 -m unittest discover -s gvm/tests -v
```

---

## Supported `.jless` / Java Features (v0.2)

* **Types:** `long`/`int` (`i64`), `double` (`f64`), `boolean`, `String` (`'static` literals + Data Stack `+`, `.length()`, `.equals()`), `ArrayList<T>` / `List<T>`, `HashMap<Long, Long>` / `Map<Long, Long>`, `GvmArena`, `var`.
* **User-Defined Generics (Compile-Time Monomorphization):** Generic value classes & records (`class Box<T>`, `record Pair<A, B>`, `class ListNode<T>`, `class MapSlot<K, V>`), nested generics (`ArrayList<ListNode<Point>>`), diamond constructors (`new ListNode<>(...)`), and generic static methods with automatic type inference (`static <T> ArrayList<T> reverse(ArrayList<T> src)`).
* **Automatic Zero-GC Interop (`GvmManaged`, `@ZeroGc` & `GvmScopeOptimizer`):** Stateful `.jless` collections (`RBTree`, `HashMap`) expose completely idiomatic Java APIs with **no `open()`, no `close()`, no `long root`, and no upfront capacity guessing** (`RBTree.create()`, `tree.insert(k, v)`, `tree.remove(k)` with free-list slot reuse; `HashMap.create()`, auto-rehashing 2× + backward-shift deletion with zero tombstones). `GvmScopeOptimizer` (built on JDK 25 `java.lang.classfile`) performs live-range escape analysis and **inter-procedural borrow-safe helper rewriting** (`helper$gvm`), scalar-replacing non-escaping locals onto pooled zero-GC arenas (`0 B` JVM heap, 16 MiB retention cap, deterministic `finally` release), failing the build on any `@ZeroGc` violation, and leaving non-`@ZeroGc` escaping instances on `Arena.ofAuto()` off-heap slabs.
* **Value Classes, Records & Sealed Interfaces:** Flat inline value classes, `record` declarations, nested inline value classes, constructors, static & instance methods (`this`), and `sealed interface ... permits ...` lowered to inline tagged unions.
* **Control Flow:** `if`/`else`, `for` (classic & enhanced `for (T v : list)`), `while`, `switch`/`case`/`default` (`:` and `->`), `break`/`continue`, `try`/`finally` (deterministic cleanup before `RESET`), primitive casts `(double)`/`(long)`/`(int)`.
* **Zero-GC Safety Checks:** Statically rejects inner-scope reference escapes, recursive or collection fields inside value classes, and invalid `ArrayList.add` tip aliasing.

---

## HotSpot OpenJDK 25 Benchmark Snapshot (`-Xmx128m`)

From `./samples/mixed-java-jless/build.sh -Xmx128m` (identical verified checksums):

| Workload | `.jless` Avg / P99 | JDK Avg / P99 | `.jless` ProcCPU / Heap / GCs | JDK ProcCPU / Heap / GCs |
| :--- | ---: | ---: | ---: | ---: |
| **ArrayList\<Point\>** (100k × 20) | 2.96 ms / **3.28 ms** | **2.56 ms** / 6.81 ms | **60 ms / 0 B / 0** | 80 ms / 154.13 MB / 7 |
| **LinkedList\<Point\>** (100k × 20) | **4.23 ms / 4.72 ms** | 4.70 ms / 14.97 ms | **140 ms / 0 B / 0** | 190 ms / 106.81 MB / 15 |
| **HashMap\<Long, Point\>** (50k × 20) | **5.79 ms / 6.50 ms** | 10.56 ms / 19.40 ms | **180 ms / 0 B / 0** | 370 ms / 145.80 MB / 33 |
| **RBTree** (100k × 15) | **19.86 ms / 20.85 ms** | 20.91 ms / 37.07 ms | **290 ms / 0 B / 0** | 460 ms / 125.89 MB / 22 |
| **Auto-Scoped Stateful RBTree** (50k Java→`.jless` × 10, no `open()`/`root`) | 12.39 ms / 13.32 ms | **7.29 ms / 11.04 ms** | 120 ms / **0 B / 0** | **80 ms** / 41.96 MB / 2 |

> **CPU trade-off:** On allocation-heavy workloads (Suites 1–5), `.jless` uses **4%–51% less total JVM process CPU** (`ProcCPU`) because JDK spends 54–294 ms on background G1GC worker threads, while `.jless` currently uses ~1.4×–2.7× more single-thread CPU (`ThrCPU`) due to per-access `MemorySegment` bounds/stack-table lookups and cross-boundary bridge calls (see [`spec/06-jvm-interop-and-jless.md`](gvm/spec/06-jvm-interop-and-jless.md)).

---

## Repository Layout

| File / Directory | Description |
| :--- | :--- |
| [`gvm/SPEC.md`](gvm/SPEC.md) | Formal GVM v0.2 specification (memory model, ISA, verifier rules) |
| [`gvm/compiler/`](gvm/compiler/JlessCompiler.java) | Pure-Java `.jless` → GVM → `.class` compiler (`Parser`, `Monomorphizer`, `Codegen`, `Verifier`, `JvmClassEmitter`, `JlessCompiler`, `GvmScopeOptimizer`) |
| [`gvm/runtime/`](gvm/runtime/GvmRuntime.java) | Off-heap `MemorySegment` Data Stack runtime (`GvmRuntime.java`), auto-growing pooled/auto `GvmArena.java`, `GvmManaged.java`, and `@ZeroGc` (`ZeroGc.java`) |
| [`samples/mixed-java-jless/`](samples/mixed-java-jless/README.md) | Packaged mixed `.java` + `.jless` sample app (`ArrayList`, `LinkedList`, `HashMap`, `RBTree`, `FastStats`, `App.java`, Gradle/Maven/`build.sh`) |
| [`gvm/bytecode.py`](gvm/bytecode.py) | Python reference ISA, inline layout engine, `.gvm` binary codec, disassembler |
| [`gvm/verifier.py`](gvm/verifier.py) | Python reference load-time abstract-interpretation bytecode & lifetime verifier |
| [`gvm/vm.py`](gvm/vm.py) | Python reference zero-GC interpreter backed by OS `mmap` Data Stacks |
| [`gvm/java_compiler.py`](gvm/java_compiler.py) | Python reference Java-subset compiler targeting GVM |
| [`gvm/jvm_backend.py`](gvm/jvm_backend.py) | Python GVM → JVM `.class` binary bytecode emitter (`0xCAFEBABE`, `MemorySegment`) |
| [`gvm/cli.py`](gvm/cli.py) | Python CLI for compiling (`.jless`/`.java` → `.gvm`/`.class`), disassembling, and executing |
| [`gvm/examples/`](gvm/examples/RBTree.java) | Standalone examples (`Demo.java`, `RBTree.java`) |
| [`gvm/tests/test_gvm.py`](gvm/tests/test_gvm.py) | End-to-end test suite (22 tests covering Python VM, verifier, pure-Java `JlessCompiler`, `GvmScopeOptimizer`, `GvmArena`, and HotSpot execution) |
