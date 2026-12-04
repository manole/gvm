"""End-to-end tests for GVM v0.2: bytecode codec, load-time verifier, mmap VM, and Go compiler."""

from __future__ import annotations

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
from gvm.go_compiler import CompileError, compile_go
from gvm.verifier import VerificationError, verify_module
from gvm.vm import GVM


class TestGVM(unittest.TestCase):
    def test_go_filter_positive_and_caller_out_region(self) -> None:
        src = """
        package main

        func FilterPositive(nums []int64) []int64 {
            var out []int64
            for i := 0; i < len(nums); i++ {
                if nums[i] > 0 {
                    out = append(out, nums[i])
                }
            }
            return out
        }

        func main() {
            var nums []int64
            nums = append(nums, -3)
            nums = append(nums, 4)
            nums = append(nums, 0)
            nums = append(nums, 9)
            nums = append(nums, -1)
            nums = append(nums, 12)
            pos := FilterPositive(nums)
            println(pos)
            println(len(pos))
        }
        """
        mod = compile_go(src)
        ret, out, stats = GVM().run(mod)
        self.assertIsNone(ret)
        self.assertEqual(out, ["[4 9 12]", "3"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertEqual(stats.heap_allocs, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_concurrent_growing_slices_multi_stack_coloring(self) -> None:
        src = """
        package main

        func main() {
            var evens []int64
            var odds []int64
            for i := 1; i <= 6; i++ {
                if i % 2 == 0 {
                    evens = append(evens, i)
                } else {
                    odds = append(odds, i)
                }
            }
            println(evens)
            println(odds)
        }
        """
        mod = compile_go(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["[2 4 6]", "[1 3 5]"])
        self.assertGreaterEqual(len([b for b in stats.peak_bytes if b > 0]), 2)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_constant_memory_across_many_iterations_via_reset(self) -> None:
        src = """
        package main

        type Pair struct {
            A int64
            B int64
        }

        func main() {
            total := 0
            for i := 0; i < 1000; i++ {
                p := Pair{A: i, B: i * 2}
                total += p.A + p.B
            }
            println(total)
        }
        """
        mod = compile_go(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["1498500"])
        self.assertGreaterEqual(stats.resets, 1000)
        self.assertEqual(stats.gc_pauses, 0)
        self.assertEqual(max(stats.peak_bytes), 16)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_zero_gc_linked_list_with_inline_struct_arena(self) -> None:
        src = """
        package main

        type Node struct {
            Val  int64
            Next int64
        }

        func SumList(nodes []Node, head int64) int64 {
            acc := 0
            cur := head
            for cur >= 0 {
                acc += nodes[cur].Val
                cur = nodes[cur].Next
            }
            return acc
        }

        func main() {
            var arena []Node
            arena = append(arena, Node{Val: 10, Next: 1})
            arena = append(arena, Node{Val: 20, Next: 2})
            arena = append(arena, Node{Val: 30, Next: -1})
            arena[1].Val = 25
            println(SumList(arena, 0))
        }
        """
        mod = compile_go(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["65"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_strings_and_concat_on_data_stack(self) -> None:
        src = """
        package main

        func Greet(name string) string {
            return "Hello, " + name + "!"
        }

        func main() {
            msg := Greet("GooseVM")
            println(msg)
            println(len(msg))
            println(msg == "Hello, GooseVM!")
        }
        """
        mod = compile_go(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["Hello, GooseVM!", "15", "true"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_float64_and_slice_f64(self) -> None:
        src = """
        package main

        func Mean(xs []float64) float64 {
            sum := 0.0
            for _, v := range xs {
                sum += v
            }
            return sum / float64(len(xs))
        }

        func main() {
            var xs []float64
            xs = append(xs, 1.5)
            xs = append(xs, 2.5)
            xs = append(xs, 5.0)
            println(Mean(xs))
            println(int64(Mean(xs)))
        }
        """
        mod = compile_go(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["3", "3"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_flat_inline_map(self) -> None:
        src = """
        package main

        func main() {
            m := make(map[int64]int64, 32)
            m[10] = 100
            m[20] = 200
            m[30] = 300
            m[20] = 250
            println(m[10])
            println(m[20])
            println(len(m))
            delete(m, 20)
            println(m[20])
            println(len(m))
        }
        """
        mod = compile_go(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["100", "250", "3", "0", "2"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_nested_inline_structs_and_methods(self) -> None:
        src = """
        package main

        type Point struct {
            X int64
            Y int64
        }

        type Rect struct {
            Origin Point
            Size   Point
        }

        func (p *Point) Move(dx int64, dy int64) {
            p.X += dx
            p.Y += dy
        }

        func (r Rect) Area() int64 {
            return r.Size.X * r.Size.Y
        }

        func main() {
            r := Rect{Origin: Point{X: 2, Y: 3}, Size: Point{X: 10, Y: 4}}
            r.Origin.Move(5, 7)
            println(r.Origin.X)
            println(r.Origin.Y)
            println(r.Area())
            r.Size = Point{X: 6, Y: 7}
            println(r.Area())
        }
        """
        mod = compile_go(src)
        # Rect is 32 contiguous bytes (Origin@0: 16B, Size@16: 16B) with zero internal pointers
        self.assertEqual(mod.structs[1].byte_size, 32)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["7", "10", "40", "42"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_closed_interface_inline_tagged_union(self) -> None:
        src = """
        package main

        type Shape interface {
            Area() int64
        }

        type Rect struct {
            W int64
            H int64
        }

        type Square struct {
            Side int64
        }

        func (r Rect) Area() int64 {
            return r.W * r.H
        }

        func (s Square) Area() int64 {
            return s.Side * s.Side
        }

        func DoubleArea(s Shape) int64 {
            return s.Area() * 2
        }

        func main() {
            r := Rect{W: 3, H: 5}
            sq := Square{Side: 4}
            println(DoubleArea(r))
            println(DoubleArea(sq))
        }
        """
        mod = compile_go(src)
        self.assertEqual(len(mod.unions), 1)
        self.assertEqual(mod.unions[0].name, "Shape")
        # 8B tag + max(16B Rect, 8B Square) = 24B inline tagged union
        self.assertEqual(mod.unions[0].byte_size, 24)
        _, out, stats = GVM().run(mod)
        self.assertEqual(out, ["30", "32"])
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_multiple_returns_defer_switch_break_continue_range(self) -> None:
        src = """
        package main

        func DivMod(a int64, b int64) (int64, int64) {
            return a / b, a % b
        }

        func Classify(n int64) string {
            switch n {
            case 1, 2:
                return "small"
            case 3:
                return "three"
            default:
                return "other"
            }
        }

        func WithDefer() int64 {
            defer println(200)
            defer println(100)
            return 42
        }

        func main() {
            q, r := DivMod(17, 5)
            println(q)
            println(r)

            println(Classify(2))
            println(Classify(3))
            println(Classify(9))

            res := WithDefer()
            println(res)

            var xs []int64
            for i := 0; i < 10; i++ {
                if i % 2 == 0 {
                    continue
                }
                if i > 7 {
                    break
                }
                xs = append(xs, i)
            }
            sum := 0
            for idx, v := range xs {
                sum += idx + v
            }
            println(xs)
            println(sum)
        }
        """
        mod = compile_go(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(
            out,
            ["3", "2", "small", "three", "other", "100", "200", "42", "[1 3 5 7]", "22"],
        )
        self.assertEqual(stats.gc_pauses, 0)
        self.assertTrue(all(b == 0 for b in stats.final_bytes))

    def test_red_black_tree_example(self) -> None:
        from pathlib import Path
        src = (Path(__file__).resolve().parent.parent / "examples" / "rbtree.go").read_text(encoding="utf-8")
        mod = compile_go(src)
        _, out, stats = GVM().run(mod)
        self.assertEqual(
            out,
            [
                "RB-Tree valid:", "true",
                "Node count:", "50",
                "Black height:", "5",
                "Search(25):", "2500", "true",
                "Search(99):", "0", "false",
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
        package main
        type Shape interface { Area() int64 }
        type Box struct { W int64; H int64 }
        func (b Box) Area() int64 { return b.W * b.H }
        func Eval(s Shape) int64 { return s.Area() }
        func main() {
            println("ok")
            println(Eval(Box{W: 6, H: 7}))
        }
        """
        mod = compile_go(src)
        raw = serialize_module(mod)
        mod2 = deserialize_module(raw)
        self.assertIn("union #0 Shape", disassemble(mod2))
        _, out, _ = GVM().run(mod2)
        self.assertEqual(out, ["ok", "42"])

    def test_compiler_rejects_inner_scope_escape(self) -> None:
        src = """
        package main

        type Box struct {
            V int64
        }

        func main() {
            outer := &Box{V: 1}
            for i := 0; i < 1; i++ {
                inner := &Box{V: 2}
                outer = inner
            }
            println(outer.V)
        }
        """
        with self.assertRaises(CompileError) as ctx:
            compile_go(src)
        self.assertIn("lifetime escape violation", str(ctx.exception))

    def test_compiler_rejects_heap_pointer_inside_struct(self) -> None:
        src = """
        package main
        type BadNode struct {
            Next *BadNode
        }
        func main() {}
        """
        with self.assertRaises(CompileError):
            compile_go(src)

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


if __name__ == "__main__":
    unittest.main()
