# GVM — Goose-Model Zero-GC Virtual Machine & Java Compiler

GVM is a JVM-inspired stack-based bytecode virtual machine built around **Goose-style zero-GC memory management**, paired with a compiler for a region-safe subset of Java.

* **Zero GC / Zero Heap:** No tracing collector, no reference counting, no `malloc`/`free`, and no GC pauses.
* **`mmap`-Backed Data Stacks:** Each execution thread owns 8 virtual-memory Data Stacks (`16 MiB` virtual reservation each, lazily committed by the OS). Allocations are bump-pointer increments; scope exits are $O(1)$ pointer rollbacks (`RESET`).
* **Inline Contiguous Layouts:** Value classes, records, nested value classes, growable lists (`ArrayList<T>`), `String`s, flat `HashMap<Long, Long>` tables, and `sealed interface` tagged unions live inline as raw bytes with zero object headers and zero internal heap pointers.
* **Load-Time Bytecode Verifier:** Static dataflow verifier enforces structured `MARK`/`RESET` nesting, no dangling return references, outlives invariants, and stack-tip exclusivity before execution.

See [SPEC.md](gvm/SPEC.md) for the quick overview, or the detailed specification suite in [`spec/`](gvm/spec/):
* [`spec/01-memory-model.md`](gvm/spec/01-memory-model.md) — `mmap` Data Stacks, packed 64-bit refs, exact inline byte layouts, and zero-GC Java idioms
* [`spec/02-bytecode-isa.md`](gvm/spec/02-bytecode-isa.md) — Complete opcode reference table and `.gvm` v2 binary wire format
* [`spec/03-verifier.md`](gvm/spec/03-verifier.md) — Abstract domain, dataflow join rules, formal safety invariants, and rejected counterexamples
* [`spec/04-java-compiler.md`](gvm/spec/04-java-compiler.md) — Region inference, multi-stack coloring, Java feature translation, restrictions, and native AOT roadmap
* [`spec/05-java-limitations-and-examples.md`](gvm/spec/05-java-limitations-and-examples.md) — Zero-GC architectural & v0.2 compiler limitations with rejected vs. valid Java code examples

---

## Quick Start

Requires Python 3.10+ (no external dependencies). Run from the repository root:

```bash
# Run the demo (caller-owned output regions + inline object arena)
python3 -m gvm.cli gvm/examples/Demo.java --stats

# Run the zero-GC 50-node Red-Black Tree (with full RB invariant checks)
python3 -m gvm.cli gvm/examples/RBTree.java --stats

# Disassemble compiled GVM bytecode
python3 -m gvm.cli gvm/examples/Demo.java --disasm

# Emit a standalone .gvm binary and run it directly
python3 -m gvm.cli gvm/examples/RBTree.java --emit /tmp/rbtree.gvm
python3 -m gvm.cli /tmp/rbtree.gvm --stats

# Run the mixed packaged .java + .jless sample project (with Gradle & Maven configs + IDE stubs)
./samples/mixed-java-jless/build.sh

# Run the test suite (21 tests, including pure-Java JlessCompiler & HotSpot JVM interop)
python3 -m unittest discover -s gvm/tests -v
```

---

## Supported Java Features (v0.2)

* **Types:** `long`/`int` (`i64`), `double` (`f64`), `boolean`, `String` (`'static` literals + Data Stack `+` concatenation, `.length()`, `.equals()`), `ArrayList<Long>`, `ArrayList<Double>`, `ArrayList<ValueClass>` (`List<T>`), `HashMap<Long, Long>` (`Map<Long, Long>` flat open-addressed table on a Data Stack), `var`.
* **Value Classes, Records & Methods:** Flat inline value classes, `record` declarations, nested inline value classes, constructors, static methods, and instance methods (`this`).
* **Closed Interfaces (`sealed interface`):** Compiled to fixed-size inline tagged unions (`[tag: u64][payload]`) with zero heap boxing.
* **Control Flow:** `if`/`else`, `for` (classic & enhanced `for (T v : list)`), `while`, `switch`/`case`/`default` (`:` and `->`), `break`/`continue`, `try`/`finally` (deterministic cleanup before `RESET`), primitive casts `(double)`/`(long)`/`(int)`.
* **Zero-GC Safety Checks:** Statically rejects inner-scope reference escapes, recursive or collection fields inside value classes, and invalid `ArrayList.add` tip aliasing.

### Zero-GC Idioms
* **Trees / Graphs / Cycles:** Store nodes inline in an `ArrayList<Node>` Data Stack arena and link them with `long` indices (see [`examples/RBTree.java`](gvm/examples/RBTree.java)).
* **Constant-Memory Loops:** Loop bodies automatically `MARK`/`RESET` their scratch Data Stacks on each iteration, keeping peak memory $O(1)$.

---

## Repository Layout

| File | Description |
| :--- | :--- |
| [`SPEC.md`](gvm/SPEC.md) | Formal GVM v0.2 specification (memory model, ISA, verifier rules) |
| [`bytecode.py`](gvm/bytecode.py) | Opcodes, inline layout engine, `.gvm` binary codec, disassembler |
| [`verifier.py`](gvm/verifier.py) | Load-time abstract-interpretation bytecode & lifetime verifier |
| [`vm.py`](gvm/vm.py) | Zero-GC interpreter backed by OS `mmap` Data Stacks |
| [`java_compiler.py`](gvm/java_compiler.py) | Python reference Java-subset lexer, parser, region inference, multi-stack coloring, codegen |
| [`jvm_backend.py`](gvm/jvm_backend.py) | Direct GVM → JVM `.class` binary bytecode emitter (`0xCAFEBABE`, `MemorySegment`) |
| [`compiler/`](gvm/compiler/JlessCompiler.java) | Pure-Java `.jless` → GVM → `.class` compiler (`Parser`, `Codegen`, `Verifier`, `JvmClassEmitter`, `JlessCompiler`) |
| [`runtime/GvmRuntime.java`](gvm/runtime/GvmRuntime.java) | Off-heap `MemorySegment` Data Stack runtime for HotSpot JVM (OpenJDK 22+) |
| [`samples/mixed-java-jless/`](samples/mixed-java-jless/README.md) | Packaged mixed `.java` + `.jless` project with `build.sh`, `build.gradle.kts`, `pom.xml`, and generated IDE stubs |
| [`cli.py`](gvm/cli.py) | CLI for compiling (`.jless`/`.java` → `.gvm`/`.class`), disassembling, and executing |
| [`examples/Demo.java`](gvm/examples/Demo.java) | `ArrayList` filtering (`r_out`) and inline value-object linked list |
| [`examples/RBTree.java`](gvm/examples/RBTree.java) | Full zero-GC Red-Black Tree (50 nodes in 2,408 bytes, 0 GC pauses) |
| [`tests/test_gvm.py`](gvm/tests/test_gvm.py) | End-to-end compiler, verifier, codec, and VM test suite |
