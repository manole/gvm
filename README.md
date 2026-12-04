# GVM — Goose-Model Zero-GC Virtual Machine & Go Compiler

GVM is a JVM-inspired stack-based bytecode virtual machine built around **Goose-style zero-GC memory management**, paired with a compiler for a region-safe subset of Go.

* **Zero GC / Zero Heap:** No tracing collector, no reference counting, no `malloc`/`free`, and no GC pauses.
* **`mmap`-Backed Data Stacks:** Each execution thread owns 8 virtual-memory Data Stacks (`16 MiB` virtual reservation each, lazily committed by the OS). Allocations are bump-pointer increments; scope exits are $O(1)$ pointer rollbacks (`RESET`).
* **Inline Contiguous Layouts:** Structs, nested structs, slices (`[]T`), strings, flat hash maps, and closed-interface tagged unions live inline as raw bytes with zero internal heap pointers.
* **Load-Time Bytecode Verifier:** Static dataflow verifier enforces structured `MARK`/`RESET` nesting, no dangling return references, outlives invariants, and stack-tip exclusivity before execution.

See [SPEC.md](gvm/SPEC.md) for the quick overview, or the detailed specification suite in [`spec/`](gvm/spec/):
* [`spec/01-memory-model.md`](gvm/spec/01-memory-model.md) — `mmap` Data Stacks, packed 64-bit refs, exact inline byte layouts, and zero-GC idioms
* [`spec/02-bytecode-isa.md`](gvm/spec/02-bytecode-isa.md) — Complete opcode reference table and `.gvm` v2 binary wire format
* [`spec/03-verifier.md`](gvm/spec/03-verifier.md) — Abstract domain, dataflow join rules, formal safety invariants, and rejected counterexamples
* [`spec/04-go-compiler.md`](gvm/spec/04-go-compiler.md) — Region inference, multi-stack coloring, Go feature translation, restrictions, and native AOT roadmap

---

## Quick Start

Requires Python 3.10+ (no external dependencies). Run from the repository root:

```bash
# Run the demo (caller-owned output regions + inline struct arena)
python3 -m gvm.cli gvm/examples/demo.go --stats

# Run the zero-GC 50-node Red-Black Tree (with full RB invariant checks)
python3 -m gvm.cli gvm/examples/rbtree.go --stats

# Disassemble compiled GVM bytecode
python3 -m gvm.cli gvm/examples/demo.go --disasm

# Emit a standalone .gvm binary and run it directly
python3 -m gvm.cli gvm/examples/rbtree.go --emit /tmp/rbtree.gvm
python3 -m gvm.cli /tmp/rbtree.gvm --stats

# Run the test suite (17 tests)
python3 -m unittest discover -s gvm/tests -v
```

---

## Supported Go Features (v0.2)

* **Types:** `int`/`int64`, `float64`, `bool`, `string` (`'static` literals + Data Stack `+` concatenation), `[]int64`, `[]float64`, `[]Struct`, `map[int64]int64` (flat open-addressed table on a Data Stack).
* **Structs & Methods:** Flat inline structs, nested inline structs, value & pointer receiver methods (`func (p *Point) Move(...)`).
* **Closed Interfaces:** Compiled to fixed-size inline tagged unions (`[tag: u64][payload]`) with zero heap boxing.
* **Control Flow:** `if`/`else`, `for` (C-style, while, infinite, `for i, v := range`), `switch`/`case`/`default`, `break`/`continue`, `defer` (LIFO before `RESET`), multiple return values, `_`.
* **Zero-GC Safety Checks:** Statically rejects inner-scope reference escapes, heap pointer fields inside structs, and invalid `append` tip aliasing.

### Zero-GC Idioms
* **Trees / Graphs / Cycles:** Store nodes inline in a `[]Node` Data Stack arena and link them with `int64` indices (see [`examples/rbtree.go`](gvm/examples/rbtree.go)).
* **Constant-Memory Loops:** Loop bodies automatically `MARK`/`RESET` their scratch Data Stacks on each iteration, keeping peak memory $O(1)$.

---

## Repository Layout

| File | Description |
| :--- | :--- |
| [`SPEC.md`](gvm/SPEC.md) | Formal GVM v0.2 specification (memory model, ISA, verifier rules) |
| [`bytecode.py`](gvm/bytecode.py) | Opcodes, inline layout engine, `.gvm` binary codec, disassembler |
| [`verifier.py`](gvm/verifier.py) | Load-time abstract-interpretation bytecode & lifetime verifier |
| [`vm.py`](gvm/vm.py) | Zero-GC interpreter backed by OS `mmap` Data Stacks |
| [`go_compiler.py`](gvm/go_compiler.py) | Go-subset lexer, parser, region inference, multi-stack coloring, codegen |
| [`cli.py`](gvm/cli.py) | CLI for compiling, disassembling, serializing, and executing `.go`/`.gvm` |
| [`examples/demo.go`](gvm/examples/demo.go) | Slice filtering (`r_out`) and inline struct linked list |
| [`examples/rbtree.go`](gvm/examples/rbtree.go) | Full zero-GC Red-Black Tree (50 nodes in 2,408 bytes, 0 GC pauses) |
| [`tests/test_gvm.py`](gvm/tests/test_gvm.py) | End-to-end compiler, verifier, codec, and VM test suite |
