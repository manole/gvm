# GVM / `.jless` — Goose-Model Zero-GC Virtual Machine & Java Compiler

GVM is a JVM-inspired stack-based bytecode virtual machine built around **Goose-style zero-GC memory management**, implemented as a **pure-Java `.jless` → JVM `.class` compiler** ([`compiler/JlessCompiler.java`](compiler/JlessCompiler.java)), **load-time bytecode & lifetime verifier** ([`compiler/Verifier.java`](compiler/Verifier.java)), **escape-analysis scope optimizer** ([`compiler/GvmScopeOptimizer.java`](compiler/GvmScopeOptimizer.java)), and **off-heap `DirectByteBuffer` runtime** ([`runtime/GvmRuntime.java`](runtime/GvmRuntime.java)).

* **Zero GC / Zero Heap:** No tracing collector, no reference counting, no `malloc`/`free`, and no GC pauses.
* **Dynamic Data Stacks & Automatic Memory Management:** Up to **32 lazily-allocated scratch stacks** (`S0..S31`, `8 MiB` each), **220 confined/pooled `GvmArena` slots** (`S32..S251`), and an ephemeral **auto-GC mount slot** (`S252`) per thread backed by auto-growing native-order off-heap `DirectByteBuffer` slabs. `GvmScopeOptimizer` automatically scalar-replaces non-escaping `.java` locals onto pooled zero-GC arenas (`0 B` heap) and leaves escaping collections on GC-reclaimed off-heap arenas.
* **Inline Contiguous Layouts & Monomorphized Generics:** Value classes, `record`s, nested value classes, user-defined generics (`Box<T>`, `ListNode<T>`, `MapSlot<K, V>`, `<T> reverse(...)`), `ArrayList<T>`, `String`s, flat `HashMap<Long, Long>`, and `sealed interface` tagged unions live inline with zero heap boxing.
* **Load-Time Bytecode Verifier:** Static dataflow verifier ([`compiler/Verifier.java`](compiler/Verifier.java)) enforces structured `MARK`/`RESET` nesting, no dangling return references, outlives invariants, and stack-tip exclusivity before `.class` emission.

See [SPEC.md](SPEC.md) for the quick overview, or the detailed specification suite in [`spec/`](spec/):
* [`spec/01-memory-model.md`](spec/01-memory-model.md) — Off-heap Data Stacks, `GvmArena`, packed 64-bit refs, exact inline byte layouts, and zero-GC idioms
* [`spec/02-bytecode-isa.md`](spec/02-bytecode-isa.md) — Complete opcode reference table (including `VEC_RESUME_*`, `VEC_EMPLACE_STRUCT`, `FSQRT`) and `.gvm` v2 binary wire format
* [`spec/03-verifier.md`](spec/03-verifier.md) — Abstract domain, dataflow join rules, formal safety invariants, and rejected counterexamples
* [`spec/04-java-compiler.md`](spec/04-java-compiler.md) — Monomorphization, region inference, multi-stack coloring, `.jless` feature translation, and roadmap
* [`spec/05-java-limitations-and-examples.md`](spec/05-java-limitations-and-examples.md) — Zero-GC architectural & compiler limits, rejected vs. valid `.jless` examples, and `.class` shipping tradeoffs
* [`spec/06-jvm-interop-and-jless.md`](spec/06-jvm-interop-and-jless.md) — Pure-Java `.jless` → `.class` backend, `GvmRuntime`/`GvmArena`, mixed Gradle/Maven builds, Goose comparison, and HotSpot benchmarks

---

## Quick Start

Run from the repository root (requires **OpenJDK 25**):

```bash
# Build & run the mixed packaged .java + .jless sample & benchmarks on HotSpot JVM
./samples/mixed-java-jless/build.sh
./samples/mixed-java-jless/build.sh -Xmx128m

# Build & run the CLBG (binary-trees & n-body) benchmarks under G1GC and ZGC (-Xmx128m)
./samples/clbg/build.sh

# Run the full end-to-end test suite
python3 -m unittest discover -s gvm/tests -v
```

---

## Package Layout

| File / Directory | Description |
| :--- | :--- |
| [`SPEC.md`](SPEC.md) | Formal GVM v0.2 specification (memory model, ISA, verifier rules) |
| [`spec/`](spec/) | Detailed 6-part specification suite |
| [`compiler/`](compiler/JlessCompiler.java) | Pure-Java `.jless` → GVM → `.class` compiler (`Bytecode`, `Parser`, `Monomorphizer`, `Codegen`, `Verifier`, `JvmClassEmitter`, `JlessCompiler`, `GvmScopeOptimizer`) |
| [`runtime/`](runtime/GvmRuntime.java) | Off-heap `DirectByteBuffer` Data Stack runtime (`GvmRuntime.java`), auto-growing pooled/auto `GvmArena.java`, `GvmManaged.java`, and `@ZeroGc` (`ZeroGc.java`) |
| [`../samples/mixed-java-jless/`](../samples/mixed-java-jless/README.md) | Packaged mixed `.java` + `.jless` project (`JLArrayList`, `JLLinkedList`, `JLHashMap`, `JLRBTree`, `FastStats`, `App.java`, Gradle/Maven/`build.sh`) |
| [`../samples/clbg/`](../samples/clbg/README.md) | Official-checksum CLBG `binary-trees` & `n-body` benchmarks (`JLBinaryTrees.jless`, `JLNBody.jless`, `ClbgRunner.java`) |
| [`tests/test_gvm.py`](tests/test_gvm.py) | End-to-end test suite testing `JlessCompiler`, `Verifier`, `GvmScopeOptimizer`, `GvmArena`, and HotSpot execution |
