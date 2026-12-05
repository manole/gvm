# 05 — Java Language Limitations & Code Examples

GVM runs Java without a heap allocator, tracing garbage collector, or reference counter by compiling a **region-safe subset of Java** onto `mmap`-backed Data Stacks with load-time lifetime verification. This document details both the **fundamental zero-GC architectural limits** and the **current v0.2 compiler limits**, paired with side-by-side code examples showing rejected patterns and their zero-GC equivalents.

---

## 1. Fundamental Zero-GC Architectural Limitations

Because all dynamic state lives on fixed `mmap` Data Stacks managed by `MARK` / `RESET` and verified statically at load time (`verify_module`), the following patterns are inherently incompatible with zero-GC execution and are **statically rejected**:

| Limitation | Why It Is Disallowed | Zero-GC Alternative |
| :--- | :--- | :--- |
| **Inner-scope reference escapes** | Objects allocated inside a `for`, `while`, or `if` block live in a `MARK`ed region that is bulk-wiped on scope exit (`RESET`). | Mutate an outer-scope value, accumulate primitives, or allocate return values onto caller-owned `r_out`. |
| **Recursive object references / `null` pointer graphs** | Value classes and `record`s are flattened inline as raw contiguous bytes with zero headers and zero internal heap pointers. | Store nodes inline in an `ArrayList<Node>` Data Stack arena and link them with `long` indices (`-1` = NIL). |
| **Collection or `String` fields inside value classes** | Embedding variable-length references inside value objects would introduce hidden internal heap pointers and break flat byte-copy semantics. | Keep collections and value arenas as separate local/parameter handles on Data Stacks. |
| **Appending to non-owning lists** | An `ArrayList` grows contiguously by bumping the active tip of its Data Stack; mutating a caller-owned parameter list would corrupt allocations above it. | Build and return a new `ArrayList` allocated directly on the caller's `r_out` stack, or append only to an owning local variable. |
| **Bounded concurrent growing containers** | Each thread owns $K = 8$ Data Stacks (`16 MiB` virtual reservation each); each simultaneously growing `ArrayList` needs its own stack tip. | Close/finish temporary lists in inner scopes (`MARK`/`RESET`) before opening more. |
| **Open polymorphism, `Object` boxing & reflection** | Without a heap or runtime object headers, the VM cannot box arbitrary dynamically loaded subclasses. | Use closed `sealed interface ... permits ...` hierarchies, which compile to fixed-size inline tagged unions (`8 + max(sizeof(T_k))`). |
| **Fixed-capacity inline `HashMap`** | `HashMap<Long, Long>` is allocated as one contiguous open-addressed table on a Data Stack and cannot reallocate on a heap when full. | Pre-size `new HashMap<>(cap)` to fit the workload (rounded up to a power of 2, minimum 16). |
| **Detached shared-heap threads** | Unstructured threads holding references into a parent's Data Stack would dangle once the parent executes `RESET`. | Structured concurrency (`StructuredTaskScope`, joining before parent `RESET`) or flat byte-copy message queues (roadmap). |

---

## 2. Current v0.2 Java-Subset Compiler Limitations

In addition to the architectural constraints above, the current v0.2 compiler ([`gvm/java_compiler.py`](../java_compiler.py)) implements a focused subset of Java:

* **Types & primitives:** Supports `long` / `int` (both mapped to 64-bit `i64`), `double` (`f64`), `boolean`, `String`, `ArrayList<Long>`, `ArrayList<Double>`, `ArrayList<ValueClass>` (`List<T>`), `HashMap<Long, Long>` (`Map<Long, Long>`), and `var`. Not yet supported: `byte`, `short`, `char`, `float`, raw arrays `T[]` (except `String[] args` in `main`), or `HashMap<String, V>`.
* **OOP & type system:** No class inheritance (`extends`), `super`, `abstract` classes, `enum`s, user-defined generics (`class Box<T>`), method/constructor overloading by parameter type (constructors dispatch by arity), or mutable `static` fields.
* **Control flow & error handling:** No `throw`, `try`/`catch`, or exception objects (only `try`/`finally` for deterministic cleanup before `RESET`); runtime traps (divide-by-zero, bounds check, full map) abort execution. No `do-while`, ternary `? :`, bitwise operators (`&`, `|`, `^`, `<<`, `>>`), or switch expressions returning values.
* **Modern Java features:** No lambdas/closures (`->` is supported for `switch` cases only), anonymous classes, pattern matching (`instanceof` / `switch` type patterns), or Stream API.
* **Standard library & I/O:** No JDK runtime or external JARs (`import` statements are parsed and ignored). Built-ins are limited to `ArrayList`/`List` (`.add`, `.get`, `.set`, `.size`), `HashMap`/`Map` (`.put`, `.get`, `.size`, `.remove`), `String` (`+`, `.length`, `.equals`), and `System.out.println(...)`.
* **Execution backend:** Currently executes on the Python `mmap`-backed interpreter ([`gvm/vm.py`](../vm.py)); native AOT compilation (C99 / x86-64) is on the roadmap.

---

## 3. Code Examples: Rejected vs. Zero-GC Idioms

### 3.1 Trees & Linked Lists (Index Arenas vs. Object References)

**Rejected** — recursive reference fields require a GC heap:
```java
public class Main {
    static class BadNode {
        long val;
        BadNode next; // CompileError: recursive reference field is disallowed in zero-GC mode
    }
    public static void main(String[] args) {}
}
```

**Rejected** — embedding a collection inside a value class:
```java
import java.util.ArrayList;

public class Main {
    static class BadHolder {
        ArrayList<Long> items; // CompileError: value class field cannot contain heap reference/collection
    }
    public static void main(String[] args) {}
}
```

**Valid (Zero-GC)** — flat inline `ArrayList<Node>` arena linked with `long` indices (`-1` = NIL), from [`examples/Demo.java`](../examples/Demo.java):
```java
import java.util.ArrayList;

public class Demo {
    static class Node {
        long val;
        long next;

        Node(long val, long next) {
            this.val = val;
            this.next = next;
        }
    }

    static long sumLinkedArena(ArrayList<Node> nodes, long head) {
        long sum = 0;
        long cur = head;
        while (cur >= 0) {
            sum += nodes.get(cur).val;
            cur = nodes.get(cur).next;
        }
        return sum;
    }

    public static void main(String[] args) {
        ArrayList<Node> arena = new ArrayList<>();
        arena.add(new Node(100, 1));
        arena.add(new Node(200, 2));
        arena.add(new Node(300, -1));
        System.out.println(sumLinkedArena(arena, 0)); // 600
    }
}
```
> For a full data-structure example, see [`examples/RBTree.java`](../examples/RBTree.java): a 50-node Red-Black Tree with left/right rotations, recoloring, lookup, and invariant verification stored in **2,408 contiguous bytes** on `S0` with **0 heap allocations** and **0 GC pauses**.

---

### 3.2 Inner-Scope Escape vs. Constant-Memory Loops

**Rejected** — assigning an inner-scope object reference to an outer variable:
```java
public class Main {
    static class Box {
        long v;
        Box(long v) { this.v = v; }
    }

    public static void main(String[] args) {
        Box outer = new Box(1);
        for (long i = 0; i < 1; i++) {
            Box inner = new Box(2);
            outer = inner; // CompileError: lifetime escape violation
        }
        System.out.println(outer.v);
    }
}
```

**Valid (Zero-GC)** — keep temporaries scoped inside the loop so each iteration `RESET`s in $O(1)$:
```java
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
            // Allocated on scratch Data Stack and wiped on every iteration: 16B peak total
            Pair p = new Pair(i, i * 2);
            total += p.a + p.b;
        }
        System.out.println(total); // 1498500
    }
}
```

---

### 3.3 Mutating Parameter Lists vs. Caller-Owned Return Regions (`r_out`)

**Rejected** — calling `.add()` on a parameter list (it does not own an open Data Stack tip):
```java
static void appendItem(ArrayList<Long> xs, long v) {
    xs.add(v); // CompileError: ArrayList does not own an open Data Stack tip
}
```

**Valid (Zero-GC)** — construct and return a new `ArrayList` directly on the caller's `r_out` Data Stack (zero copies):
```java
static ArrayList<Long> filterPositive(ArrayList<Long> nums) {
    ArrayList<Long> out = new ArrayList<>(); // opened directly on caller's r_out
    for (long i = 0; i < nums.size(); i++) {
        if (nums.get(i) > 0) {
            out.add(nums.get(i));
        }
    }
    return out; // closed and handed back without heap allocation or copying
}
```

---

### 3.4 Concurrently Growing Lists (Multi-Stack Coloring)

Two lists growing inside the same loop are automatically colored onto distinct Data Stacks (`S0` and `S1`):
```java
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
        System.out.println(evens); // [2, 4, 6]
        System.out.println(odds);  // [1, 3, 5]
    }
}
```

---

### 3.5 Polymorphism via `sealed interface` (Inline Tagged Unions)

Instead of heap-boxed objects and vtables, `sealed interface` compiles to a fixed-size inline tagged union:
```java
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
        return s.area() * 2; // compiles to UNION_TAG -> UNION_UNPACK -> INVOKE
    }

    public static void main(String[] args) {
        System.out.println(doubleArea(new Rect(3, 5))); // 30
        System.out.println(doubleArea(new Square(4)));  // 32
    }
}
```

---

### 3.6 Nested Inline Value Classes, `record`s, `HashMap`, `double` & `try`/`finally`

```java
import java.util.ArrayList;
import java.util.HashMap;

public class Main {
    // Flattened inline: Rect is 32 contiguous bytes (origin@0: 16B, size@16: 16B)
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
            return size.x * size.y;
        }
    }

    // Inline multi-field return value allocated directly on caller's r_out
    record DivResult(long quot, long rem) {}

    static DivResult divMod(long a, long b) {
        return new DivResult(a / b, a % b);
    }

    static double mean(ArrayList<Double> xs) {
        double sum = 0.0;
        for (double v : xs) {
            sum += v;
        }
        return sum / (double) xs.size();
    }

    static long withCleanup() {
        try {
            return 42;
        } finally {
            // Runs deterministically before RET and before RESET unwinds marks
            System.out.println("cleanup");
        }
    }

    public static void main(String[] args) {
        Rect r = new Rect(new Point(2, 3), new Point(10, 4));
        r.origin.move(5, 7);
        System.out.println(r.area()); // 40

        DivResult dr = divMod(17, 5);
        System.out.println(dr.quot()); // 3
        System.out.println(dr.rem());  // 2

        ArrayList<Double> xs = new ArrayList<>();
        xs.add(1.5);
        xs.add(2.5);
        xs.add(5.0);
        System.out.println(mean(xs)); // 3

        HashMap<Long, Long> m = new HashMap<>(32);
        m.put(10, 100);
        m.put(20, 250);
        m.remove(20);
        System.out.println(m.get(10)); // 100
        System.out.println(m.size());  // 1

        System.out.println(withCleanup()); // prints "cleanup", then "42"
    }
}
```

---

## 4. Running & Inspecting Examples

```bash
# Run bundled examples with zero-GC Data Stack telemetry
python3 -m gvm.cli gvm/examples/Demo.java --stats
python3 -m gvm.cli gvm/examples/RBTree.java --stats

# Inspect generated GVM bytecode and inline layouts
python3 -m gvm.cli gvm/examples/Demo.java --disasm

# Run the full test suite covering all examples and static rejections
python3 -m unittest discover -s gvm/tests -v
```
