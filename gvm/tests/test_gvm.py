"""End-to-end tests for pure-Java GVM / .jless compiler, load-time Verifier, GvmScopeOptimizer & HotSpot runtime."""

from __future__ import annotations

import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parent.parent.parent

COMPILER_AND_RUNTIME_FILES = [
    str(ROOT / "gvm" / "runtime" / "GvmManaged.java"),
    str(ROOT / "gvm" / "runtime" / "ZeroGc.java"),
    str(ROOT / "gvm" / "runtime" / "GvmRuntime.java"),
    str(ROOT / "gvm" / "runtime" / "GvmArena.java"),
    str(ROOT / "gvm" / "compiler" / "Bytecode.java"),
    str(ROOT / "gvm" / "compiler" / "Verifier.java"),
    str(ROOT / "gvm" / "compiler" / "Parser.java"),
    str(ROOT / "gvm" / "compiler" / "Monomorphizer.java"),
    str(ROOT / "gvm" / "compiler" / "Codegen.java"),
    str(ROOT / "gvm" / "compiler" / "JvmClassEmitter.java"),
    str(ROOT / "gvm" / "compiler" / "JlessCompiler.java"),
    str(ROOT / "gvm" / "compiler" / "GvmScopeOptimizer.java"),
]


class TestGVM(unittest.TestCase):
    compiler_tmp: tempfile.TemporaryDirectory[str]
    compiler_cp: str

    @classmethod
    def setUpClass(cls) -> None:
        if shutil.which("java") is None:
            raise unittest.SkipTest("java runtime not installed")
        cls.compiler_tmp = tempfile.TemporaryDirectory()
        cls.compiler_cp = cls.compiler_tmp.name
        subprocess.run(
            ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", cls.compiler_cp, *COMPILER_AND_RUNTIME_FILES],
            check=True,
            capture_output=True,
            text=True,
        )

    @classmethod
    def tearDownClass(cls) -> None:
        if hasattr(cls, "compiler_tmp"):
            cls.compiler_tmp.cleanup()

    def compile_and_run_jless(self, src: str, class_name: str = "Main") -> list[str]:
        with tempfile.TemporaryDirectory() as tmp:
            src_path = Path(tmp) / f"{class_name}.jless"
            src_path.write_text(src, encoding="utf-8")
            subprocess.run(
                ["java", "-cp", self.compiler_cp, "gvm.compiler.JlessCompiler", str(src_path), "-d", tmp],
                check=True,
                capture_output=True,
                text=True,
            )
            cls_file = Path(tmp) / f"{class_name}.class"
            self.assertEqual(cls_file.read_bytes()[:4], b"\xca\xfe\xba\xbe")
            proc = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", class_name],
                check=True,
                capture_output=True,
                text=True,
            )
            return proc.stdout.strip().splitlines()

    def run_java_snippet(self, class_name: str, java_src: str) -> list[str]:
        with tempfile.TemporaryDirectory() as tmp:
            src_path = Path(tmp) / f"{class_name}.java"
            src_path.write_text(java_src, encoding="utf-8")
            subprocess.run(
                [
                    "java", "-m", "jdk.compiler/com.sun.tools.javac.Main",
                    "-d", tmp, "-cp", self.compiler_cp, str(src_path),
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            proc = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", class_name],
                check=True,
                capture_output=True,
                text=True,
            )
            return proc.stdout.strip().splitlines()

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
        out = self.compile_and_run_jless(src)
        self.assertEqual(out, ["[4, 9, 12]", "3"])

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
        out = self.compile_and_run_jless(src)
        self.assertEqual(out, ["[2, 4, 6]", "[1, 3, 5]"])

    def test_constant_memory_across_many_iterations_via_reset(self) -> None:
        src = """
        public class LoopReset {
            static class Pair {
                long a;
                long b;

                Pair(long a, long b) {
                    this.a = a;
                    this.b = b;
                }
            }

            public static long sumPairs() {
                long total = 0;
                for (long i = 0; i < 1000; i++) {
                    Pair p = new Pair(i, i * 2);
                    total += p.a + p.b;
                }
                return total;
            }
        }
        """
        with tempfile.TemporaryDirectory() as tmp:
            jless_path = Path(tmp) / "LoopReset.jless"
            jless_path.write_text(src, encoding="utf-8")
            subprocess.run(
                ["java", "-cp", self.compiler_cp, "gvm.compiler.JlessCompiler", str(jless_path), "-d", tmp],
                check=True,
                capture_output=True,
                text=True,
            )
            driver = Path(tmp) / "Driver.java"
            driver.write_text(
                """
                import gvm.runtime.GvmRuntime;
                public class Driver {
                    public static void main(String[] args) {
                        GvmRuntime rt = GvmRuntime.current();
                        rt.resetStats();
                        long sum = LoopReset.sumPairs();
                        System.out.println(sum);
                        System.out.println(rt.resets >= 1000);
                        System.out.println(rt.totalPeakBytes());
                        System.out.println(rt.totalFinalBytes());
                    }
                }
                """,
                encoding="utf-8",
            )
            subprocess.run(
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", tmp, "-cp", f"{tmp}:{self.compiler_cp}", str(driver)],
                check=True,
                capture_output=True,
                text=True,
            )
            proc = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "Driver"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.stdout.strip().splitlines(), ["1498500", "true", "16", "0"])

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
        out = self.compile_and_run_jless(src)
        self.assertEqual(out, ["65"])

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
        out = self.compile_and_run_jless(src)
        self.assertEqual(out, ["Hello, GooseVM!", "15", "true"])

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
        out = self.compile_and_run_jless(src)
        self.assertEqual(out, ["3", "3"])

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
        out = self.compile_and_run_jless(src)
        self.assertEqual(out, ["100", "250", "3", "0", "2"])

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
        out = self.compile_and_run_jless(src)
        self.assertEqual(out, ["7", "10", "40", "42"])

        # Also assert Rect compiles to exact 32-byte contiguous inline layout
        layout_out = self.run_java_snippet(
            "CheckRectLayout",
            f"""
            import gvm.compiler.Bytecode;
            import gvm.compiler.Codegen;
            public class CheckRectLayout {{
                public static void main(String[] args) {{
                    Bytecode.Module mod = Codegen.compile({json.dumps(src)});
                    for (Bytecode.StructDef s : mod.structs) {{
                        if (s.name.equals("Rect")) System.out.println(s.byteSize);
                    }}
                }}
            }}
            """,
        )
        self.assertEqual(layout_out, ["32"])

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
        out = self.compile_and_run_jless(src)
        self.assertEqual(out, ["30", "32"])

        union_out = self.run_java_snippet(
            "CheckUnionLayout",
            f"""
            import gvm.compiler.Bytecode;
            import gvm.compiler.Codegen;
            public class CheckUnionLayout {{
                public static void main(String[] args) {{
                    Bytecode.Module mod = Codegen.compile({json.dumps(src)});
                    System.out.println(mod.unions.size() + ":" + mod.unions.get(0).name + ":" + mod.unions.get(0).byteSize);
                }}
            }}
            """,
        )
        self.assertEqual(union_out, ["1:Shape:24"])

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
        out = self.compile_and_run_jless(src)
        self.assertEqual(
            out,
            ["3", "2", "small", "three", "other", "100", "200", "42", "[1, 3, 5, 7]", "22"],
        )

    def test_compiler_rejects_invalid_zero_gc_constructs(self) -> None:
        out = self.run_java_snippet(
            "CompilerRejectCheck",
            """
            import gvm.compiler.Bytecode;
            import gvm.compiler.Codegen;

            public class CompilerRejectCheck {
                static String checkCompile(String src) {
                    try {
                        Codegen.compile(src);
                        return "ACCEPTED";
                    } catch (Bytecode.CompileException ex) {
                        return ex.getMessage();
                    }
                }

                public static void main(String[] args) {
                    String e1 = checkCompile(
                        "public class Main { static class Box { long v; Box(long v) { this.v = v; } } "
                        + "public static void main(String[] args) { Box outer = new Box(1); "
                        + "for (long i = 0; i < 1; i++) { Box inner = new Box(2); outer = inner; } "
                        + "System.out.println(outer.v); } }"
                    );
                    System.out.println(e1.contains("lifetime escape violation"));

                    String e2 = checkCompile(
                        "public class Main { static class BadNode { BadNode next; } public static void main(String[] args) {} }"
                    );
                    System.out.println(!e2.equals("ACCEPTED"));

                    String e3 = checkCompile(
                        "import java.util.ArrayList; public class Main { static class BadHolder { ArrayList<Long> items; } "
                        + "public static void main(String[] args) {} }"
                    );
                    System.out.println(!e3.equals("ACCEPTED"));
                }
            }
            """,
        )
        self.assertEqual(out, ["true", "true", "true"])

    def test_java_verifier_rejects_dangling_ref_unclosed_mark_and_double_open(self) -> None:
        out = self.run_java_snippet(
            "VerifierRejectCheck",
            """
            import gvm.compiler.Bytecode.*;
            import gvm.compiler.Bytecode.Module;
            import gvm.compiler.Verifier;
            import java.util.List;

            public class VerifierRejectCheck {
                static String checkVerify(Module mod) {
                    try {
                        Verifier.verifyModule(mod);
                        return "ACCEPTED";
                    } catch (VerificationException ex) {
                        return ex.getMessage();
                    }
                }

                public static void main(String[] args) {
                    // 1. Dangling return reference invalidated by RESET
                    StructDef st = new StructDef("Item");
                    st.fields.add(new FieldDef("x", ValueType.i64()));
                    st.computeLayout(List.of(st));
                    FunctionDef badReturn = new FunctionDef(
                        "BadReturn", 1, -1, List.of(), List.of(ValueType.refStruct(0, 0)), List.of(),
                        List.of(
                            new Instruction(Op.MARK, 0, 0, null),
                            new Instruction(Op.ALLOC_STRUCT, 0, 0, null),
                            new Instruction(Op.RESET, 0, 0, null),
                            new Instruction(Op.RET, 0, 0, null)
                        )
                    );
                    String r1 = checkVerify(new Module(List.of(st), List.of(), List.of(), List.of(badReturn), 0));
                    System.out.println(r1.contains("invalidates live reference"));

                    // 2. Unclosed MARK on return
                    FunctionDef leakMark = new FunctionDef(
                        "LeakMark", 1, -1, List.of(), List.of(), List.of(),
                        List.of(
                            new Instruction(Op.MARK, 0, 0, null),
                            new Instruction(Op.RET_VOID, 0, 0, null)
                        )
                    );
                    String r2 = checkVerify(new Module(List.of(), List.of(), List.of(), List.of(leakMark), 0));
                    System.out.println(r2.contains("unclosed MARKs"));

                    // 3. Double VEC_OPEN on same DataStack
                    FunctionDef doubleOpen = new FunctionDef(
                        "DoubleOpen", 1, -1, List.of(), List.of(), List.of(),
                        List.of(
                            new Instruction(Op.VEC_OPEN_I64, 0, 0, null),
                            new Instruction(Op.VEC_OPEN_I64, 0, 0, null),
                            new Instruction(Op.RET_VOID, 0, 0, null)
                        )
                    );
                    String r3 = checkVerify(new Module(List.of(), List.of(), List.of(), List.of(doubleOpen), 0));
                    System.out.println(r3.contains("already open"));
                }
            }
            """,
        )
        self.assertEqual(out, ["true", "true", "true"])

    def test_pure_java_jless_compiler_builds_and_runs_on_hotspot(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            jless_dir = ROOT / "samples" / "mixed-java-jless" / "src" / "main" / "jless"
            subprocess.run(
                ["java", "-cp", self.compiler_cp, "gvm.compiler.JlessCompiler", str(jless_dir), "-d", tmp],
                check=True,
                capture_output=True,
                text=True,
            )
            rbtree_cls = Path(tmp) / "com" / "example" / "zerogc" / "JLRBTree.class"
            self.assertEqual(rbtree_cls.read_bytes()[:4], b"\xca\xfe\xba\xbe")

            caller_src = Path(tmp) / "JavaCompilerCheck.java"
            caller_src.write_text(
                """
                import com.example.zerogc.FastStats;
                import com.example.zerogc.JLRBTree;
                import java.util.Arrays;

                public class JavaCompilerCheck {
                    public static void main(String[] args) {
                        System.out.println(JLRBTree.verifyTree(300));
                        System.out.println(Arrays.toString(FastStats.filterPositive(new long[]{-1, 7, -4, 12})));
                    }
                }
                """,
                encoding="utf-8",
            )
            subprocess.run(
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", tmp, "-cp", f"{tmp}:{self.compiler_cp}", str(caller_src)],
                check=True,
                capture_output=True,
                text=True,
            )
            proc = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "JavaCompilerCheck"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.stdout.strip().splitlines(), ["true", "[7, 12]"])

    def test_mixed_java_jless_sample_project_builds_and_runs(self) -> None:
        sample = ROOT / "samples" / "mixed-java-jless"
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
        with tempfile.TemporaryDirectory() as tmp:
            jless_dir = ROOT / "samples" / "mixed-java-jless" / "src" / "main" / "jless"
            subprocess.run(
                ["java", "-cp", self.compiler_cp, "gvm.compiler.JlessCompiler", str(jless_dir), "-d", tmp],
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
                        JLRBTree t = JLRBTree.create();
                        for (long i = 0; i < 100; i++) t.insert(i, i * 10);
                        long baseBytes = t.offHeapBytes();
                        for (long round = 0; round < 500; round++) {
                            long k = round % 100;
                            if (!t.remove(k)) return false;
                            t.insert(k, (k + round) * 10);
                        }
                        if (t.offHeapBytes() != baseBytes || t.size() != 100 || !t.verify()) return false;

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
                        var tmx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
                        for (int i = 0; i < 200; i++) localSumWithHelpers(200);
                        tmx.getCurrentThreadAllocatedBytes();
                        long before = tmx.getCurrentThreadAllocatedBytes();
                        long res = 0;
                        for (int i = 0; i < 100; i++) res = localSumWithHelpers(200);
                        long after = tmx.getCurrentThreadAllocatedBytes();
                        System.out.println("localSum=" + res + " heap=" + (after - before));

                        int caught = 0;
                        for (int i = 0; i < 500; i++) {
                            try { throwingLocal(); } catch (IllegalStateException ex) { caught++; }
                        }
                        System.out.println("caught=" + caught);
                        System.out.println("loopRecreate=" + loopRecreateAndChurn());
                        System.out.println("churnOk=" + churnFreeListAndBackwardShift());
                        System.out.println("localStr=" + localToString().contains("mode=pooled"));

                        JLRBTree esc = buildEscaping();
                        long[] crossThreadVal = new long[1];
                        Thread worker = new Thread(() -> {
                            crossThreadVal[0] = esc.lookup(555);
                        });
                        worker.start();
                        worker.join();
                        System.out.println("crossThread=" + crossThreadVal[0] + " autoStr=" + esc.toString().contains("mode=auto"));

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
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", tmp, "-cp", f"{tmp}:{self.compiler_cp}", str(app_src)],
                check=True,
                capture_output=True,
                text=True,
            )
            opt = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "gvm.compiler.GvmScopeOptimizer", tmp, self.compiler_cp],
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
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "AutoMemTest"],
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

            # Verify @ZeroGc fails optimization when an annotated method leaks a GvmManaged collection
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
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", str(bad_dir), "-cp", f"{tmp}:{self.compiler_cp}", str(bad_src)],
                check=True,
                capture_output=True,
                text=True,
            )
            bad_opt = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "gvm.compiler.GvmScopeOptimizer", str(bad_dir), tmp, self.compiler_cp],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(bad_opt.returncode, 0)
            self.assertIn("@ZeroGc violation in BadZeroGc.badReturn", bad_opt.stderr)
            self.assertIn("returned from method (ARETURN)", bad_opt.stderr)

    def test_clbg_binary_trees_and_nbody_sample(self) -> None:
        clbg_dir = ROOT / "samples" / "clbg"
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(
                ["java", "-cp", self.compiler_cp, "gvm.compiler.JlessCompiler", str(clbg_dir / "src" / "main" / "jless"), "-d", tmp],
                check=True,
                capture_output=True,
                text=True,
            )
            subprocess.run(
                [
                    "java", "-m", "jdk.compiler/com.sun.tools.javac.Main",
                    "-d", tmp, "-cp", f"{tmp}:{self.compiler_cp}",
                    str(clbg_dir / "src" / "main" / "java" / "com" / "example" / "clbg" / "ClbgRunner.java"),
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            run = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "com.example.clbg.ClbgRunner", "10", "50000"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("CLBG binary-trees(N=10) check : 135854 (exact match)", run.stdout)
            self.assertIn("CLBG n-body(1,000) energy     : -0.169075164 -> -0.169087605 (exact CLBG reference match)", run.stdout)
            self.assertIn(".jless Heap = 0 B", run.stdout)

    def test_scimark_benchmark_sample(self) -> None:
        scimark_dir = ROOT / "samples" / "scimark"
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(
                ["java", "-cp", self.compiler_cp, "gvm.compiler.JlessCompiler", str(scimark_dir / "src" / "main" / "jless"), "-d", tmp],
                check=True,
                capture_output=True,
                text=True,
            )
            subprocess.run(
                [
                    "java", "-m", "jdk.compiler/com.sun.tools.javac.Main",
                    "-d", tmp, "-cp", f"{tmp}:{self.compiler_cp}",
                    str(scimark_dir / "src" / "main" / "java" / "com" / "example" / "scimark" / "SciMarkRunner.java"),
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            run = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "com.example.scimark.SciMarkRunner", "--quick"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("Checksums: ALL EXACT MATCH", run.stdout)
            self.assertIn("(0 GCs)", run.stdout)
            self.assertIn("final off-heap = 0 B", run.stdout)

    def test_limit_order_book_sample(self) -> None:
        ob_dir = ROOT / "samples" / "orderbook"
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(
                ["java", "-cp", self.compiler_cp, "gvm.compiler.JlessCompiler", str(ob_dir / "src" / "main" / "jless"), "-d", tmp],
                check=True,
                capture_output=True,
                text=True,
            )
            subprocess.run(
                [
                    "java", "-m", "jdk.compiler/com.sun.tools.javac.Main",
                    "-d", tmp, "-cp", f"{tmp}:{self.compiler_cp}",
                    str(ob_dir / "src" / "main" / "java" / "com" / "example" / "orderbook" / "OrderBookRunner.java"),
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            opt = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "gvm.compiler.GvmScopeOptimizer", tmp, self.compiler_cp],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("OrderBookRunner.runJlessSession: local JLLimitOrderBook -> scalar-replaced + pooled zero-GC arena (0 B heap) [@ZeroGc verified]", opt.stdout)
            run = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "com.example.orderbook.OrderBookRunner", "50000", "2", "20000"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("Verified exact 7-way book match (50000 events):", run.stdout)
            self.assertIn("final off-heap = 0 B", run.stdout)

    def test_i32_counted_loops_bitwise_and_allocating_veclen_hoisting(self) -> None:
        src = """
            package demo;
            import java.util.ArrayList;

            public class IntBitwiseDemo {
                static class Slot {
                    long key;
                    double weight;
                    Slot(long key, double weight) {
                        this.key = key;
                        this.weight = weight;
                    }
                }

                static double dotAndShift(ArrayList<Double> a, ArrayList<Double> b, int n) {
                    double s = 0.0;
                    for (int i = 0; i < n; i++) {
                        s = s + a.get(i) * b.get(i);
                    }
                    return s;
                }

                static int bitMix32(int x, int mask) {
                    int a = ((x << 3) ^ (x >>> 2)) & mask;
                    int b = (a | 7) >> 1;
                    return b;
                }

                static long bitMix64(long x, long mask) {
                    long a = ((x << 5) ^ (x >>> 3)) & mask;
                    long b = (a | 15L) >> 2;
                    return b;
                }

                public static void main(String[] args) {
                    ArrayList<Double> a = new ArrayList<>();
                    ArrayList<Double> b = new ArrayList<>();
                    for (int i = 0; i < 8; i++) {
                        a.add((double) (i + 1));
                        b.add((double) (10 - i));
                    }
                    System.out.println((long) dotAndShift(a, b, 8));
                    System.out.println(bitMix32(12345, 255));
                    System.out.println(bitMix64(987654321L, 1023L));

                    ArrayList<Slot> slots = new ArrayList<>();
                    slots.add(new Slot(10L, 2.0));
                    long sum = 0L;
                    for (int i = 0; i < 5; i++) {
                        int idx = (int) slots.size();
                        slots.add(new Slot((long) idx, (double) (idx << 1)));
                        sum = sum + slots.get(idx).key + (long) slots.get(idx).weight;
                    }
                    System.out.println(sum);
                }
            }
            """
        arena_src = """
            package demo;
            import gvm.runtime.GvmArena;
            import java.util.ArrayList;

            public class SlotArena {
                static class Slot {
                    long key;
                    double weight;
                    Slot(long key, double weight) {
                        this.key = key;
                        this.weight = weight;
                    }
                }

                public static ArrayList<Slot> create(GvmArena arena) {
                    ArrayList<Slot> slots = new ArrayList<>();
                    slots.add(new Slot(10L, 2.0));
                    return slots;
                }

                public static long growAndRead(GvmArena arena, ArrayList<Slot> slots, int extra) {
                    long sum = 0L;
                    for (int i = 0; i < extra; i++) {
                        int idx = (int) slots.size();
                        slots.add(new Slot((long) idx, (double) (idx << 1)));
                        sum = sum + slots.get(idx).key + (long) slots.get(idx).weight;
                    }
                    return sum;
                }
            }
            """
        with tempfile.TemporaryDirectory() as tmp:
            jless_path = Path(tmp) / "IntBitwiseDemo.jless"
            jless_path.write_text(src, encoding="utf-8")
            arena_path = Path(tmp) / "SlotArena.jless"
            arena_path.write_text(arena_src, encoding="utf-8")
            subprocess.run(
                ["java", "-cp", self.compiler_cp, "gvm.compiler.JlessCompiler", str(jless_path), str(arena_path), "-d", tmp],
                check=True,
                capture_output=True,
                text=True,
            )
            javap = subprocess.run(
                ["java", "-m", "jdk.jdeps/com.sun.tools.javap.Main", "-c", "-p", "-cp", tmp, "demo.IntBitwiseDemo"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("iinc", javap.stdout)
            self.assertIn("if_icmpge", javap.stdout)
            self.assertIn("vecGetF64LenInt", javap.stdout)

            javap_arena = subprocess.run(
                ["java", "-m", "jdk.jdeps/com.sun.tools.javap.Main", "-c", "-p", "-cp", tmp, "demo.SlotArena"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("vecGetStructFieldLenInt", javap_arena.stdout)
            self.assertIn("vecGetStructFieldF64LenInt", javap_arena.stdout)

            run = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "demo.IntBitwiseDemo"],
                check=True,
                capture_output=True,
                text=True,
            )
            exp_m32 = (((((12345 << 3) ^ (12345 >> 2)) & 255) | 7) >> 1)
            exp_m64 = (((((987654321 << 5) ^ (987654321 >> 3)) & 1023) | 15) >> 2)
            self.assertEqual(
                run.stdout.strip().splitlines(),
                ["192", str(exp_m32), str(exp_m64), "45"],
            )

            # Also run SlotArena from Java to exercise allocating vecLen reload!
            harness = Path(tmp) / "RunSlotArena.java"
            harness.write_text(
                """
                import gvm.runtime.GvmArena;
                import demo.SlotArena;
                public class RunSlotArena {
                    public static void main(String[] args) {
                        try (GvmArena a = GvmArena.open(4096)) {
                            long h = SlotArena.create(a);
                            System.out.println(SlotArena.growAndRead(a, h, 5));
                        }
                    }
                }
                """,
                encoding="utf-8",
            )
            subprocess.run(
                ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", tmp, "-cp", f"{tmp}:{self.compiler_cp}", str(harness)],
                check=True,
                capture_output=True,
                text=True,
            )
            run_arena = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "RunSlotArena"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertEqual(run_arena.stdout.strip(), "45")

    def test_automatic_long_loop_versioning_and_fallback(self) -> None:
        src = """
            package demo;
            import java.util.ArrayList;

            public class LoopOptDemo {
                static double axpyLong(ArrayList<Double> y, ArrayList<Double> x, double a, long start, long n) {
                    for (long i = start; i < n; i++) {
                        if (i < 0) continue;
                        y.set(i, y.get(i) + a * x.get(i));
                    }
                    double s = 0.0;
                    for (long k = 0; k < n; k++) {
                        s = s + y.get(k);
                    }
                    return s;
                }

                public static void main(String[] args) {
                    ArrayList<Double> y = new ArrayList<>();
                    ArrayList<Double> x = new ArrayList<>();
                    for (long i = 0; i < 6; i++) {
                        y.add((double) i);
                        x.add(2.0);
                    }
                    // Fast I32 versioned path (start >= 0)
                    System.out.println((long) axpyLong(y, x, 3.0, 0, 6));
                    // 64-bit fallback path (start < 0 triggers range guard -> exact slow loop)
                    System.out.println((long) axpyLong(y, x, 1.0, -2, 6));
                }
            }
            """
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "LoopOptDemo.jless"
            p.write_text(src, encoding="utf-8")
            subprocess.run(
                ["java", "-cp", self.compiler_cp, "gvm.compiler.JlessCompiler", str(p), "-d", tmp],
                check=True,
                capture_output=True,
                text=True,
            )
            javap = subprocess.run(
                ["java", "-m", "jdk.jdeps/com.sun.tools.javap.Main", "-c", "-p", "-cp", tmp, "demo.LoopOptDemo"],
                check=True,
                capture_output=True,
                text=True,
            )
            self.assertIn("iinc", javap.stdout)
            self.assertIn("if_icmpge", javap.stdout)
            self.assertIn("vecGetF64LenInt", javap.stdout)
            self.assertIn("_gvm$LoopOptDemo__axpyLong$fast", javap.stdout)
            run = subprocess.run(
                ["java", "-cp", f"{tmp}:{self.compiler_cp}", "demo.LoopOptDemo"],
                check=True,
                capture_output=True,
                text=True,
            )
            # y starts [0,1,2,3,4,5] sum=15; +6*6=36 -> 51; +6*2=12 -> 63
            self.assertEqual(run.stdout.strip().splitlines(), ["51", "63"])


if __name__ == "__main__":
    unittest.main()
