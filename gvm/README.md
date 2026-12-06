# GVM / `.jless` — Goose-Model Zero-GC Virtual Machine & Java Compiler

GVM is a JVM-inspired stack-based bytecode virtual machine built around **Goose-style zero-GC memory management**, paired with a **pure-Java `.jless` → JVM `.class` compiler** ([`compiler/JlessCompiler.java`](compiler/JlessCompiler.java)) and a Python reference VM.

* **Zero GC / Zero Heap:** No tracing collector, no reference counting, no `malloc`/`free`, and no GC pauses.
* **Dynamic Data Stacks & Automatic Memory Management:** Up to **32 lazily-allocated scratch stacks** (`S0..S31`), **220 confined/pooled `GvmArena` slots** (`S32..S251`), and an ephemeral **`Arena.ofAuto()` mount slot** (`S252`) per thread backed by auto-growing off-heap `MemorySegment`s. `GvmScopeOptimizer` automatically scalar-replaces non-escaping `.java` locals onto pooled zero-GC arenas (`0 B` heap) and leaves escaping collections on GC-managed `Arena.ofAuto()`.
* **Inline Contiguous Layouts & Monomorphized Generics:** Value classes, `record`s, nested value classes, user-defined generics (`Box<T>`, `ListNode<T>`, `MapSlot<K, V>`, `<T> reverse(...)`), `ArrayList<T>`, `String`s, flat `HashMap<Long, Long>`, and `sealed interface` tagged unions live inline with zero heap boxing.
* **Load-Time Bytecode Verifier:** Static dataflow verifier enforces structured `MARK`/`RESET` nesting, no dangling return references, outlives invariants, and stack-tip exclusivity before execution or `.class` emission.

See [SPEC.md](SPEC.md) for the quick overview, or the detailed specification suite in [`spec/`](spec/):
* [`spec/01-memory-model.md`](spec/01-memory-model.md) — Off-heap Data Stacks, `GvmArena`, packed 64-bit refs, exact inline byte layouts, and zero-GC idioms
* [`spec/02-bytecode-isa.md`](spec/02-bytecode-isa.md) — Complete opcode reference table (including `VEC_RESUME_*`) and `.gvm` v2 binary wire format
* [`spec/03-verifier.md`](spec/03-verifier.md) — Abstract domain, dataflow join rules, formal safety invariants, and rejected counterexamples
* [`spec/04-java-compiler.md`](spec/04-java-compiler.md) — Monomorphization, region inference, multi-stack coloring, `.jless` feature translation, and roadmap
* [`spec/05-java-limitations-and-examples.md`](spec/05-java-limitations-and-examples.md) — Zero-GC architectural & compiler limits, rejected vs. valid `.jless` examples, and `.class` shipping tradeoffs
* [`spec/06-jvm-interop-and-jless.md`](spec/06-jvm-interop-and-jless.md) — Pure-Java `.jless` → `.class` backend, `GvmRuntime`/`GvmArena`, mixed Gradle/Maven builds, Goose comparison, and HotSpot benchmarks

---

## Quick Start

Run from the repository root:

```bash
# Build & run the mixed packaged .java + .jless sample & benchmarks on HotSpot JVM (OpenJDK 22+/25)
./samples/mixed-java-jless/build.sh
./samples/mixed-java-jless/build.sh -Xmx128m

# Run Python reference VM examples
python3 -m gvm.cli gvm/examples/Demo.java --stats
python3 -m gvm.cli gvm/examples/RBTree.java --stats
python3 -m gvm.cli gvm/examples/Demo.java --disasm

# Emit a standalone .gvm binary and run it directly
python3 -m gvm.cli gvm/examples/RBTree.java --emit /tmp/rbtree.gvm
python3 -m gvm.cli /tmp/rbtree.gvm --stats

# Run the full test suite (22 tests)
python3 -m unittest discover -s gvm/tests -v
```

---

## Package Layout

| File / Directory | Description |
| :--- | :--- |
| [`SPEC.md`](SPEC.md) | Formal GVM v0.2 specification (memory model, ISA, verifier rules) |
| [`compiler/`](compiler/JlessCompiler.java) | Pure-Java `.jless` → GVM → `.class` compiler (`Bytecode`, `Parser`, `Monomorphizer`, `Codegen`, `Verifier`, `JvmClassEmitter`, `JlessCompiler`, `GvmScopeOptimizer`) |
| [`runtime/`](runtime/GvmRuntime.java) | Off-heap `MemorySegment` Data Stack runtime (`GvmRuntime.java`), auto-growing pooled/auto `GvmArena.java`, `GvmManaged.java`, and `@ZeroGc` (`ZeroGc.java`) |
| [`../samples/mixed-java-jless/`](../samples/mixed-java-jless/README.md) | Packaged mixed `.java` + `.jless` project (`JLArrayList`, `JLLinkedList`, `JLHashMap`, `JLRBTree`, `FastStats`, `App.java`, Gradle/Maven/`build.sh`) |
| [`bytecode.py`](bytecode.py) | Python reference opcodes, inline layout engine, `.gvm` binary codec, disassembler |
| [`verifier.py`](verifier.py) | Python reference load-time abstract-interpretation bytecode & lifetime verifier |
| [`vm.py`](vm.py) | Python reference zero-GC interpreter backed by OS `mmap` Data Stacks |
| [`java_compiler.py`](java_compiler.py) | Python reference Java-subset compiler targeting GVM |
| [`jvm_backend.py`](jvm_backend.py) | Python GVM → JVM `.class` binary bytecode emitter (`0xCAFEBABE`, `MemorySegment`) |
| [`cli.py`](cli.py) | CLI for compiling (`.jless`/`.java` → `.gvm`/`.class`), disassembling, and executing |
| [`examples/`](examples/RBTree.java) | Standalone examples (`Demo.java`, `RBTree.java`) |
| [`tests/test_gvm.py`](tests/test_gvm.py) | End-to-end test suite (22 tests) |
