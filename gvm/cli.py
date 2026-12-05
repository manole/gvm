"""CLI to compile zero-GC Java (.jless/.java) to GVM or JVM .class bytecode, disassemble, verify, and run."""

from __future__ import annotations

import argparse
from pathlib import Path

from .bytecode import deserialize_module, disassemble, serialize_module
from .java_compiler import compile_java
from .jvm_backend import emit_class_file
from .vm import GVM


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="GVM: Goose-Model Zero-GC Virtual Machine & .jless Compiler")
    parser.add_argument("source", help="Path to a .jless / .java source file or .gvm bytecode binary")
    parser.add_argument("--disasm", action="store_true", help="Print disassembled GVM bytecode")
    parser.add_argument("--emit", metavar="OUT.gvm", help="Write serialized .gvm bytecode to file")
    parser.add_argument("--emit-class", metavar="OUT_DIR", help="Compile directly to a JVM .class file in OUT_DIR")
    parser.add_argument("--class-name", metavar="NAME", help="JVM internal class name (default: source filename stem)")
    parser.add_argument("--stats", action="store_true", help="Print zero-GC Data Stack telemetry")
    args = parser.parse_args(argv)

    path = Path(args.source)
    if path.suffix == ".gvm":
        module = deserialize_module(path.read_bytes())
    else:
        module = compile_java(path.read_text(encoding="utf-8"))

    if args.emit:
        Path(args.emit).write_bytes(serialize_module(module))

    if args.disasm:
        print(disassemble(module))

    if args.emit_class:
        cls_name = args.class_name or path.stem
        out_path = emit_class_file(module, cls_name, args.emit_class)
        print(f"Compiled {path} -> {out_path} ({out_path.stat().st_size} bytes)")
        return 0

    vm = GVM()
    ret, out, stats = vm.run(module)
    for line in out:
        print(line)

    if args.stats:
        print("\n--- GVM Zero-GC Telemetry ---")
        print(f"Instructions executed : {stats.instructions_executed}")
        print(f"Bump allocations      : {stats.bump_allocs}")
        print(f"O(1) RESET wipes      : {stats.resets}")
        print(f"Heap allocations      : {stats.heap_allocs}")
        print(f"GC pauses             : {stats.gc_pauses}")
        print(f"Peak bytes per stack  : {stats.peak_bytes}")
        print(f"Final bytes per stack : {stats.final_bytes}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
