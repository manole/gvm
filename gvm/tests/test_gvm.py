"""End-to-end tests for GVM v0.2: bytecode codec, load-time verifier, mmap VM, and Java compiler."""

from __future__ import annotations

from pathlib import Path
import unittest

from gvm.bytecode import (
    FieldDef,
    FunctionDef,
    Instruction,
    Module,
    Op,
    StructDef,
    ValueType,
    deserialize_module,
    disassemble,
    serialize_module,
)
from gvm.java_compiler import CompileError, compile_java
from gvm.jvm_backend import compile_module_to_class, emit_class_file
from gvm.verifier import VerificationError, verify_module
from gvm.vm import GVM


class TestGVM(unittest.TestCase):
    def test_java_filter_positive_and_caller_out_region(self) -> None:
        src = """
        import java.util.ArrayList;

        public class Main {
            static ArrayList<Long> filterPositive(ArrayList<Long> nums) {
                ArrayList<Long> out = new ArrayList<>();
                for (long i = 0; i < nums.size(); i++) {
                    if (nums.get(i) > 0) {
                        out.add(nums.get(i));
                    }
                }
                return out;
            }

            public static void main(String[] args) {
                ArrayList<Long> nums = new ArrayList<>();
                nums.add(-3);
                nums.add(4);
                nums.add(0);
                nums.add(9);
                nums.add(-1);
                nums.add(12);
                ArrayList<Long> pos = filterPositive(nums);
                System.out.println(pos);
                System.out.println(pos.size());
            }
        }
        """
        mod = compile_java(src)
        ret, out, stats = GVM().run(mod)
        self.assertIsNone(ret)
        self.assertEqual(out, ["[4, 9, 12]", "3"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertEqual(stats.heap_allocs, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_concurrent_growing_lists_multi_stack_coloring(self) -> None:
        src = """
        import java.util.ArrayList;

        public class Main {
            public static void main(String[] args) {
                ArrayList<Long> evens = new ArrayList<>();
                ArrayList<Long> odds = new ArrayList<>();
                for (long i = 1; i <= 6; i++) {
                    if (i % 2 == 0) {
                        evens.add(i);
                    } else {
                        odds.add(i);
                    }
                }
                System.out.println(evens);
                System.out.println(odds);
            }
        }
        """
        mod = compile_java(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["[2, 4, 6]", "[1, 3, 5]"])
        self.assertGreaterEqual(len([b for b in stats.peak_bytes if b > 0]), 2)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_constant_memory_across_many_iterations_via_reset(self) -> None:
        src = """
        public class Main {
            static class Pair {
                long a;
                long b;

                Pair(long a, long b) {
                    this.a = a;
                    this.b = b;
                }
            }

            public static void main(String[] args) {
                long total = 0;
                for (long i = 0; i < 1000; i++) {
                    Pair p = new Pair(i, i * 2);
                    total += p.a + p.b;
                }
                System.out.println(total);
            }
        }
        """
        mod = compile_java(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["1498500"])
        self.assertGreaterEqual(stats.resets, 1000)
        self.assertEqual(stats.gc_pauses, 0)
        self.assertEqual(max(stats.peak_bytes), 16)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_zero_gc_linked_list_with_inline_object_arena(self) -> None:
        src = """
        import java.util.ArrayList;

        public class Main {
            static class Node {
                long val;
                long next;

                Node(long val, long next) {
                    this.val = val;
                    this.next = next;
                }
            }

            static long sumList(ArrayList<Node> nodes, long head) {
                long acc = 0;
                long cur = head;
                while (cur >= 0) {
                    acc += nodes.get(cur).val;
                    cur = nodes.get(cur).next;
                }
                return acc;
            }

            public static void main(String[] args) {
                ArrayList<Node> arena = new ArrayList<>();
                arena.add(new Node(10, 1));
                arena.add(new Node(20, 2));
                arena.add(new Node(30, -1));
                arena.get(1).val = 25;
                System.out.println(sumList(arena, 0));
            }
        }
        """
        mod = compile_java(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["65"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_strings_and_concat_on_data_stack(self) -> None:
        src = """
        public class Main {
            static String greet(String name) {
                return "Hello, " + name + "!";
            }

            public static void main(String[] args) {
                String msg = greet("GooseVM");
                System.out.println(msg);
                System.out.println(msg.length());
                System.out.println(msg.equals("Hello, GooseVM!"));
            }
        }
        """
        mod = compile_java(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["Hello, GooseVM!", "15", "true"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_double_and_arraylist_double(self) -> None:
        src = """
        import java.util.ArrayList;

        public class Main {
            static double mean(ArrayList<Double> xs) {
                double sum = 0.0;
                for (double v : xs) {
                    sum += v;
                }
                return sum / (double) xs.size();
            }

            public static void main(String[] args) {
                ArrayList<Double> xs = new ArrayList<>();
                xs.add(1.5);
                xs.add(2.5);
                xs.add(5.0);
                System.out.println(mean(xs));
                System.out.println((long) mean(xs));
            }
        }
        """
        mod = compile_java(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["3", "3"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_flat_inline_hashmap(self) -> None:
        src = """
        import java.util.HashMap;

        public class Main {
            public static void main(String[] args) {
                HashMap<Long, Long> m = new HashMap<>(32);
                m.put(10, 100);
                m.put(20, 200);
                m.put(30, 300);
                m.put(20, 250);
                System.out.println(m.get(10));
                System.out.println(m.get(20));
                System.out.println(m.size());
                m.remove(20);
                System.out.println(m.get(20));
                System.out.println(m.size());
            }
        }
        """
        mod = compile_java(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["100", "250", "3", "0", "2"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_nested_inline_value_classes_and_methods(self) -> None:
        src = """
        public class Main {
            static class Point {
                long x;
                long y;

                Point(long x, long y) {
                    this.x = x;
                    this.y = y;
                }

                void move(long dx, long dy) {
                    this.x += dx;
                    this.y += dy;
                }
            }

            static class Rect {
                Point origin;
                Point size;

                Rect(Point origin, Point size) {
                    this.origin = origin;
                    this.size = size;
                }

                long area() {
                    return this.size.x * this.size.y;
                }
            }

            public static void main(String[] args) {
                Rect r = new Rect(new Point(2, 3), new Point(10, 4));
                r.origin.move(5, 7);
                System.out.println(r.origin.x);
                System.out.println(r.origin.y);
                System.out.println(r.area());
                r.size = new Point(6, 7);
                System.out.println(r.area());
            }
        }
        """
        mod = compile_java(src)
        # Rect is 32 contiguous bytes (origin@0: 16B, size@16: 16B) with zero internal pointers
        rect_struct = next(s for s in mod.structs if s.name == "Rect")
        self.assertEqual(rect_struct.byte_size, 32)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["7", "10", "40", "42"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_sealed_interface_inline_tagged_union(self) -> None:
        src = """
        sealed interface Shape permits Rect, Square {
            long area();
        }

        final class Rect implements Shape {
            long w;
            long h;

            Rect(long w, long h) {
                this.w = w;
                this.h = h;
            }

            public long area() {
                return w * h;
            }
        }

        final class Square implements Shape {
            long side;

            Square(long side) {
                this.side = side;
            }

            public long area() {
                return side * side;
            }
        }

        public class Main {
            static long doubleArea(Shape s) {
                return s.area() * 2;
            }

            public static void main(String[] args) {
                Rect r = new Rect(3, 5);
                Square sq = new Square(4);
                System.out.println(doubleArea(r));
                System.out.println(doubleArea(sq));
            }
        }
        """
        mod = compile_java(src)
        self.assertEqual(len(mod.unions), 1)
        self.assertEqual(mod.unions[0].name, "Shape")
        # 8B tag + max(16B Rect, 8B Square) = 24B inline tagged union
        self.assertEqual(mod.unions[0].byte_size, 24)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["30", "32"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_records_try_finally_switch_break_continue_foreach(self) -> None:
        src = """
        import java.util.ArrayList;

        public class Main {
            record DivResult(long quot, long rem) {}

            static DivResult divMod(long a, long b) {
                return new DivResult(a / b, a % b);
            }

            static String classify(long n) {
                switch (n) {
                    case 1, 2:
                        return "small";
                    case 3:
                        return "three";
                    default:
                        return "other";
                }
            }

            static long withFinally() {
                try {
                    try {
                        return 42;
                    } finally {
                        System.out.println(100);
                    }
                } finally {
                    System.out.println(200);
                }
            }

            public static void main(String[] args) {
                DivResult dr = divMod(17, 5);
                System.out.println(dr.quot());
                System.out.println(dr.rem());

                System.out.println(classify(2));
                System.out.println(classify(3));
                System.out.println(classify(9));

                long res = withFinally();
                System.out.println(res);

                ArrayList<Long> xs = new ArrayList<>();
                for (long i = 0; i < 10; i++) {
                    if (i % 2 == 0) {
                        continue;
                    }
                    if (i > 7) {
                        break;
                    }
                    xs.add(i);
                }
                long sum = 0;
                long idx = 0;
                for (long v : xs) {
                    sum += idx + v;
                    idx++;
                }
                System.out.println(xs);
                System.out.println(sum);
            }
        }
        """
        mod = compile_java(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(
            out,
            ["3", "2", "small", "three", "other", "100", "200", "42", "[1, 3, 5, 7]", "22"],
        )
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_red_black_tree_example(self) -> None:
        src = (Path(__file__).resolve().parent.parent / "examples" / "RBTree.java").read_text(encoding="utf-8")
        mod = compile_java(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(
            out,
            [
                "RB-Tree valid:", "true",
                "Node count:", "50",
                "Black height:", "5",
                "search(25):", "2500", "true",
                "search(99):", "0", "false",
            ],
        )
        # 8B vec header + 50 * 48B RBNode = 2408B exact inline arena footprint
        self.assertEqual(stats.peak_bytes[0], 2408)
        self.assertEqual(stats.peak_bytes[1], 48)
        self.assertEqual(stats.gc_pauses, 0)
        self.assertEqual(stats.heap_allocs, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_binary_serialization_roundtrip(self) -> None:
        src = """
        sealed interface Shape permits Box {
            long area();
        }
        record Box(long w, long h) implements Shape {
            public long area() { return w * h; }
        }
        public class Main {
            static long eval(Shape s) { return s.area(); }
            public static void main(String[] args) {
                System.out.println("ok");
                System.out.println(eval(new Box(6, 7)));
            }
        }
        """
        mod = compile_java(src)
        raw = serialize_module(mod)
        mod2 = deserialize_module(raw)
        self.assertIn("union #0 Shape", disassemble(mod2))
        _, out, _ = GVM().run(mod2)
        self.assertEqual(out, ["ok", "42"])

    def test_compiler_rejects_inner_scope_escape(self) -> None:
        src = """
        public class Main {
            static class Box {
                long v;
                Box(long v) { this.v = v; }
            }

            public static void main(String[] args) {
                Box outer = new Box(1);
                for (long i = 0; i < 1; i++) {
                    Box inner = new Box(2);
                    outer = inner;
                }
                System.out.println(outer.v);
            }
        }
        """
        with self.assertRaises(CompileError) as ctx:
            compile_java(src)
        self.assertIn("lifetime escape violation", str(ctx.exception))

    def test_compiler_rejects_recursive_reference_inside_value_class(self) -> None:
        src = """
        public class Main {
            static class BadNode {
                BadNode next;
            }
            public static void main(String[] args) {}
        }
        """
        with self.assertRaises(CompileError):
            compile_java(src)

    def test_compiler_rejects_collection_field_inside_value_class(self) -> None:
        src = """
        import java.util.ArrayList;

        public class Main {
            static class BadHolder {
                ArrayList<Long> items;
            }
            public static void main(String[] args) {}
        }
        """
        with self.assertRaises(CompileError):
            compile_java(src)

    def test_verifier_rejects_dangling_return_ref(self) -> None:
        st = StructDef("Item", [FieldDef("x", ValueType.i64())])
        st.compute_layout()
        bad_fn = FunctionDef(
            name="BadReturn",
            num_regions=1,
            param_types=[],
            return_types=[ValueType.ref_struct(0, 0)],
            local_types=[],
            code=[
                Instruction(Op.MARK, 0),
                Instruction(Op.ALLOC_STRUCT, 0, 0),
                Instruction(Op.RESET, 0),
                Instruction(Op.RET),
            ],
        )
        mod = Module(structs=[st], functions=[bad_fn], entry_func=0)
        with self.assertRaises(VerificationError) as ctx:
            verify_module(mod)
        self.assertIn("invalidates live reference", str(ctx.exception))

    def test_verifier_rejects_unclosed_mark(self) -> None:
        bad_fn = FunctionDef(
            name="LeakMark",
            num_regions=1,
            param_types=[],
            return_types=[],
            local_types=[],
            code=[
                Instruction(Op.MARK, 0),
                Instruction(Op.RET_VOID),
            ],
        )
        mod = Module(structs=[], functions=[bad_fn], entry_func=0)
        with self.assertRaises(VerificationError) as ctx:
            verify_module(mod)
        self.assertIn("unclosed MARKs", str(ctx.exception))

    def test_verifier_rejects_double_vec_open_same_stack(self) -> None:
        bad_fn = FunctionDef(
            name="DoubleOpen",
            num_regions=1,
            param_types=[],
            return_types=[],
            local_types=[],
            code=[
                Instruction(Op.VEC_OPEN_I64, 0),
                Instruction(Op.VEC_OPEN_I64, 0),
                Instruction(Op.RET_VOID),
            ],
        )
        mod = Module(structs=[], functions=[bad_fn], entry_func=0)
        with self.assertRaises(VerificationError) as ctx:
            verify_module(mod)
        self.assertIn("already open", str(ctx.exception))


    def test_jvm_class_backend_compiles_and_runs_on_hotspot(self) -> None:
        import shutil
        import subprocess
        import tempfile

        if shutil.which("java") is None:
            self.skipTest("java runtime not installed")

        root = Path(__file__).resolve().parent.parent.parent
        jless_src = (root / "gvm" / "examples" / "Demo.java").read_text(encoding="utf-8")
        mod = compile_java(jless_src)
        cls_bytes = compile_module_to_class(mod, "Demo")
        self.assertEqual(cls_bytes[:4], b"\xca\xfe\xba\xbe")

        with tempfile.TemporaryDirectory() as tmp:
            emit_class_file(mod, "Demo", tmp)
            # Compile GvmRuntime + a tiny regular Java caller
            caller_src = Path(tmp) / "Caller.java"
            caller_src.write_text(
                """
                import java.util.Arrays;
                public class Caller {
                    public static void main(String[] args) {
                        System.out.println(Arrays.toString(Demo.filterPositive(new long[]{-5, 10, -2, 25, 7})));
                    }
                }
                """,
                encoding="utf-8",
            )
            subprocess.run(
                [
                    "java", "-m", "jdk.compiler/com.sun.tools.javac.Main",
                    "-d", tmp, "-cp", tmp,
                    str(root / "gvm" / "runtime" / "GvmManaged.java"),
                    str(root / "gvm" / "runtime" / "GvmRuntime.java"),
                    str(root / "gvm" / "runtime" / "GvmArena.java"),
                    str(caller_src),
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            proc = subprocess.run(
                ["java", "-cp", tmp, "Caller"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.stdout.strip().splitlines(), ["[10, 25, 7]"])

    def test_pure_java_jless_compiler_builds_and_runs_on_hotspot(self) -> None:
        import shutil
        import subprocess
        import tempfile

        if shutil.which("java") is None:
            self.skipTest("java runtime not installed")

        root = Path(__file__).resolve().parent.parent.parent
        compiler_files = [
            str(root / "gvm" / "runtime" / "GvmManaged.java"),
            str(root / "gvm" / "runtime" / "ZeroGc.java"),
            str(root / "gvm" / "runtime" / "GvmRuntime.java"),
            str(root / "gvm" / "runtime" / "GvmArena.java"),
            str(root / "gvm" / "compiler" / "Bytecode.java"),
            str(root / "gvm" / "compiler" / "Verifier.java"),
            str(root / "gvm" / "compiler" / "Parser.java"),
            str(root / "gvm" / "compiler" / "Monomorphizer.java"),
            str(root / "gvm" / "compiler" / "Codegen.java"),
            str(root / "gvm" / "compiler" / "JvmClassEmitter.java"),
            str(root / "gvm" / "compiler" / "JlessCompiler.java"),
            str(root / "gvm" / "compiler" / "GvmScopeOptimizer.java"),
        ]

        with tempfile.TemporaryDirectory() as tmp:
            # 1. Build the pure-Java .jless compiler + runtime
            subprocess.run(
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", tmp, *compiler_files],
                check=True,
                capture_output=True,
                text=True,
            )

            # 2. Compile samples/mixed-java-jless/src/main/jless using the pure-Java JlessCompiler
            jless_dir = root / "samples" / "mixed-java-jless" / "src" / "main" / "jless"
            subprocess.run(
                ["java", "-cp", tmp, "gvm.compiler.JlessCompiler", str(jless_dir), "-d", tmp],
                check=True,
                capture_output=True,
                text=True,
            )
            rbtree_cls = Path(tmp) / "com" / "example" / "zerogc" / "JLRBTree.class"
            self.assertEqual(rbtree_cls.read_bytes()[:4], b"\xca\xfe\xba\xbe")

            # 3. Compile a regular Java caller & verify packaged .jless classes + static escape rejection
            caller_src = Path(tmp) / "JavaCompilerCheck.java"
            caller_src.write_text(
                """
                import com.example.zerogc.FastStats;
                import com.example.zerogc.JLRBTree;
                import gvm.compiler.Bytecode;
                import gvm.compiler.Codegen;
                import java.util.Arrays;

                public class JavaCompilerCheck {
                    public static void main(String[] args) {
                        System.out.println(JLRBTree.verifyTree(300));
                        System.out.println(Arrays.toString(FastStats.filterPositive(new long[]{-1, 7, -4, 12})));
                        boolean rejectedEscape = false;
                        try {
                            Codegen.compile(
                                "public class Bad { static class Box { long v; Box(long v) { this.v = v; } } "
                                + "public static void main(String[] a) { Box o = new Box(1); "
                                + "for (long i = 0; i < 1; i++) { Box in = new Box(2); o = in; } } }"
                            );
                        } catch (Bytecode.CompileException ex) {
                            rejectedEscape = ex.getMessage().contains("lifetime escape violation");
                        }
                        System.out.println(rejectedEscape);
                    }
                }
                """,
                encoding="utf-8",
            )
            subprocess.run(
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", tmp, "-cp", tmp, str(caller_src)],
                check=True,
                capture_output=True,
                text=True,
            )
            proc = subprocess.run(
                ["java", "-cp", tmp, "JavaCompilerCheck"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.stdout.strip().splitlines(), ["true", "[7, 12]", "true"])

    def test_mixed_java_jless_sample_project_builds_and_runs(self) -> None:
        import shutil
        import subprocess

        if shutil.which("java") is None:
            self.skipTest("java runtime not installed")

        root = Path(__file__).resolve().parent.parent.parent
        sample = root / "samples" / "mixed-java-jless"
        try:
            proc = subprocess.run(
                [str(sample / "build.sh")],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("[Zero-GC .jless] Mixed Java + .jless Sample ready!", proc.stdout)
            self.assertIn("countDistinct               : 6", proc.stdout)
            self.assertIn("scoreBatch(100)             : 10650", proc.stdout)
            self.assertIn("JLArrayList<Long> test      : 3010", proc.stdout)
            self.assertIn("12-stack dynamic pool test  : 12000", proc.stdout)
            self.assertIn("JLLinkedList<Long> test     : 10090", proc.stdout)
            self.assertIn("JLHashMap<L,L> test         : 2501", proc.stdout)
            self.assertIn("JLRBTree.verifyTree(2,000)  : true", proc.stdout)
            self.assertIn("GvmScopeOptimizer:", proc.stdout)
            self.assertIn("Auto-scoped @ZeroGc demo    : OK", proc.stdout)
            self.assertIn("Escaping Arena.ofAuto() tree: JLRBTree[offHeap=", proc.stdout)
            self.assertIn("300 live auto JLHashMaps    : sum=1345500", proc.stdout)
            self.assertIn("GvmArena cross-arena guard  : true", proc.stdout)
            self.assertIn("GvmArena use-after-close    : true", proc.stdout)
            self.assertIn(".jless JVM Heap = 0 B", proc.stdout)
            stub = sample / "build" / "generated-stubs" / "com" / "example" / "zerogc" / "JLHashMap.java"
            self.assertTrue(stub.exists())
            stub_txt = stub.read_text(encoding="utf-8")
            self.assertIn("package com.example.zerogc;", stub_txt)
            self.assertIn("implements gvm.runtime.GvmManaged", stub_txt)
            self.assertIn("public static JLHashMap create()", stub_txt)
        finally:
            shutil.rmtree(sample / "build", ignore_errors=True)

    def test_gvm_scope_optimizer_auto_memory_and_escape_fallback(self) -> None:
        import shutil
        import subprocess
        import tempfile

        if shutil.which("java") is None:
            self.skipTest("java runtime not installed")

        root = Path(__file__).resolve().parent.parent.parent
        compiler_files = [
            str(root / "gvm" / "runtime" / "GvmManaged.java"),
            str(root / "gvm" / "runtime" / "ZeroGc.java"),
            str(root / "gvm" / "runtime" / "GvmRuntime.java"),
            str(root / "gvm" / "runtime" / "GvmArena.java"),
            str(root / "gvm" / "compiler" / "Bytecode.java"),
            str(root / "gvm" / "compiler" / "Verifier.java"),
            str(root / "gvm" / "compiler" / "Parser.java"),
            str(root / "gvm" / "compiler" / "Monomorphizer.java"),
            str(root / "gvm" / "compiler" / "Codegen.java"),
            str(root / "gvm" / "compiler" / "JvmClassEmitter.java"),
            str(root / "gvm" / "compiler" / "JlessCompiler.java"),
            str(root / "gvm" / "compiler" / "GvmScopeOptimizer.java"),
        ]

        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", tmp, *compiler_files],
                check=True,
                capture_output=True,
                text=True,
            )
            jless_dir = root / "samples" / "mixed-java-jless" / "src" / "main" / "jless"
            subprocess.run(
                ["java", "-cp", tmp, "gvm.compiler.JlessCompiler", str(jless_dir), "-d", tmp],
                check=True,
                capture_output=True,
                text=True,
            )

            app_src = Path(tmp) / "AutoMemTest.java"
            app_src.write_text(
                """
                import com.example.zerogc.JLHashMap;
                import com.example.zerogc.JLRBTree;
                import gvm.runtime.GvmArena;
                import gvm.runtime.ZeroGc;
                import java.lang.management.ManagementFactory;

                public class AutoMemTest {
                    private static void insertBatch(JLRBTree t, long n) {
                        for (long i = 0; i < n; i++) {
                            t.insert(i * 17 + 3, i * 5);
                        }
                    }

                    private static long queryHelper(JLRBTree t, long key) {
                        return t.lookup(key);
                    }

                    @ZeroGc
                    static long localSumWithHelpers(long n) {
                        JLRBTree t = JLRBTree.create();
                        insertBatch(t, n);
                        return queryHelper(t, 10 * 17 + 3);
                    }

                    @ZeroGc
                    static void throwingLocal() {
                        JLRBTree t = JLRBTree.create();
                        t.insert(1, 99);
                        if (t.lookup(1) == 99) {
                            throw new IllegalStateException("boom");
                        }
                    }

                    @ZeroGc
                    static long loopRecreateAndChurn() {
                        long acc = 0;
                        for (int iter = 0; iter < 500; iter++) {
                            JLHashMap m = JLHashMap.create();
                            m.put(iter, iter, iter * 2L);
                            acc += m.getSum(iter);
                        }
                        return acc;
                    }

                    @ZeroGc
                    static boolean churnFreeListAndBackwardShift() {
                        // 1. JLRBTree free-list slot reuse: 500 insert+remove cycles keep offHeapBytes constant!
                        JLRBTree t = JLRBTree.create();
                        for (long i = 0; i < 100; i++) t.insert(i, i * 10);
                        long baseBytes = t.offHeapBytes();
                        for (long round = 0; round < 500; round++) {
                            long k = round % 100;
                            if (!t.remove(k)) return false;
                            t.insert(k, (k + round) * 10);
                        }
                        if (t.offHeapBytes() != baseBytes || t.size() != 100 || !t.verify()) return false;

                        // 2. JLHashMap auto-rehash (16 -> 4096) + backward-shift deletion (zero tombstones!)
                        JLHashMap m = JLHashMap.create();
                        for (long i = 0; i < 2000; i++) m.put(i, i, i * 2);
                        if (m.size() != 2000 || m.capacity() < 2048) return false;
                        long mapBaseBytes = m.offHeapBytes();
                        for (long round = 0; round < 1000; round++) {
                            long k = round % 2000;
                            if (!m.remove(k)) return false;
                            m.put(k, k + 1, k * 2 + 1);
                        }
                        return m.offHeapBytes() == mapBaseBytes && m.size() == 2000 && m.getSum(0) == 2;
                    }

                    static String localToString() {
                        JLRBTree t = JLRBTree.create();
                        t.insert(7, 70);
                        return t.toString();
                    }

                    static JLRBTree buildEscaping() {
                        JLRBTree t = JLRBTree.create();
                        for (long i = 0; i < 600; i++) {
                            t.insert(i, i * 10);
                        }
                        return t;
                    }

                    public static void main(String[] args) throws Exception {
                        // 1. Warm up @ZeroGc localSumWithHelpers (inter-procedural!) and assert 0 B JVM heap!
                        var tmx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
                        for (int i = 0; i < 200; i++) localSumWithHelpers(200);
                        tmx.getCurrentThreadAllocatedBytes();
                        long before = tmx.getCurrentThreadAllocatedBytes();
                        long res = 0;
                        for (int i = 0; i < 100; i++) res = localSumWithHelpers(200);
                        long after = tmx.getCurrentThreadAllocatedBytes();
                        System.out.println("localSum=" + res + " heap=" + (after - before));

                        // 2. 500 throwing calls must not leak pooled arena slots
                        int caught = 0;
                        for (int i = 0; i < 500; i++) {
                            try { throwingLocal(); } catch (IllegalStateException ex) { caught++; }
                        }
                        System.out.println("caught=" + caught);

                        // 3. 500 loop recreations reuse pooled arena via O(1) reset
                        System.out.println("loopRecreate=" + loopRecreateAndChurn());

                        // 4. Free-list slot reuse + auto-rehash + backward-shift deletion
                        System.out.println("churnOk=" + churnFreeListAndBackwardShift());

                        // 5. Local pooled toString() without escaping
                        System.out.println("localStr=" + localToString().contains("mode=pooled"));

                        // 6. Escaping Arena.ofAuto() cross-thread handoff + auto-growth from 16 KiB
                        JLRBTree esc = buildEscaping();
                        long[] crossThreadVal = new long[1];
                        Thread worker = new Thread(() -> {
                            crossThreadVal[0] = esc.lookup(555);
                        });
                        worker.start();
                        worker.join();
                        System.out.println("crossThread=" + crossThreadVal[0] + " autoStr=" + esc.toString().contains("mode=auto"));

                        // 7. Explicit small GvmArena.open(4096) auto-grows transparently
                        try (GvmArena tiny = GvmArena.open(4096)) {
                            long h = JLRBTree.create(tiny);
                            for (long i = 0; i < 1000; i++) {
                                JLRBTree.insert(tiny, h, i, i * 2);
                            }
                            System.out.println("autoGrow=" + JLRBTree.lookup(tiny, h, 999) + " cap=" + (tiny.capacityBytes() > 4096));
                        }
                    }
                }
                """,
                encoding="utf-8",
            )
            subprocess.run(
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", tmp, "-cp", tmp, str(app_src)],
                check=True,
                capture_output=True,
                text=True,
            )
            opt = subprocess.run(
                ["java", "-cp", tmp, "gvm.compiler.GvmScopeOptimizer", tmp],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("AutoMemTest.localSumWithHelpers: local JLRBTree -> scalar-replaced + pooled zero-GC arena (0 B heap) [@ZeroGc verified]", opt.stdout)
            self.assertIn("AutoMemTest.insertBatch$gvm: synthesized inter-procedural borrow-safe overload", opt.stdout)
            self.assertIn("AutoMemTest.queryHelper$gvm: synthesized inter-procedural borrow-safe overload", opt.stdout)
            self.assertIn("AutoMemTest.localToString: local JLRBTree -> scalar-replaced + pooled zero-GC arena (0 B heap)", opt.stdout)
            self.assertIn("AutoMemTest.buildEscaping: escaping JLRBTree (returned from method (ARETURN)) -> kept Arena.ofAuto() off-heap", opt.stdout)

            run = subprocess.run(
                ["java", "-cp", tmp, "AutoMemTest"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                run.stdout.strip().splitlines(),
                [
                    "localSum=50 heap=0",
                    "caught=500",
                    "loopRecreate=374250",
                    "churnOk=true",
                    "localStr=true",
                    "crossThread=5550 autoStr=true",
                    "autoGrow=1998 cap=true",
                ],
            )

            # Verify @ZeroGc FAILS optimization when an annotated method leaks a GvmManaged collection!
            bad_dir = Path(tmp) / "bad_zerogc"
            bad_dir.mkdir()
            bad_src = bad_dir / "BadZeroGc.java"
            bad_src.write_text(
                """
                import com.example.zerogc.JLRBTree;
                import gvm.runtime.ZeroGc;

                public class BadZeroGc {
                    @ZeroGc
                    public static JLRBTree badReturn() {
                        JLRBTree t = JLRBTree.create();
                        t.insert(1, 2);
                        return t;
                    }
                }
                """,
                encoding="utf-8",
            )
            subprocess.run(
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", str(bad_dir), "-cp", tmp, str(bad_src)],
                check=True,
                capture_output=True,
                text=True,
            )
            bad_opt = subprocess.run(
                ["java", "-cp", tmp, "gvm.compiler.GvmScopeOptimizer", str(bad_dir), tmp],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(bad_opt.returncode, 0)
            self.assertIn("@ZeroGc violation in BadZeroGc.badReturn", bad_opt.stderr)
            self.assertIn("returned from method (ARETURN)", bad_opt.stderr)


if __name__ == "__main__":
    unittest.main()
