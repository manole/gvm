# 05 — `.jless` / Java Language Limitations & Code Examples

GVM runs zero-GC Java (`.jless`) without a heap allocator, tracing garbage collector, or reference counter by compiling a **region-safe subset of Java** onto off-heap `DirectByteBuffer` Data Stacks with load-time lifetime verification. This document details the **fundamental zero-GC architectural limits**, the **current v0.2 compiler limits**, **instance & `.class` distribution tradeoffs**, and side-by-side **rejected vs. valid `.jless` code examples**.

---

## 1. Fundamental Zero-GC Architectural Limitations

Because all dynamic state lives on off-heap Data Stacks managed by `MARK` / `RESET` (or explicit `AutoCloseable` `GvmArena`s) and verified statically at load time (`Verifier.verifyModule`), the following patterns are inherently incompatible with zero-GC execution and are **statically rejected**:

| Limitation | Why It Is Disallowed | Zero-GC Alternative |
| :--- | :--- | :--- |
| **Inner-scope reference escapes** | Objects allocated inside a `for`, `while`, or `if` block live in a `MARK`ed region that is bulk-wiped on scope exit (`RESET`). | Mutate an outer-scope value, return via caller-owned `r_out`, or allocate into an explicit caller-owned `GvmArena`. |
| **Recursive object references / `null` pointer graphs** | Value classes and `record`s are flattened inline as raw contiguous bytes with zero headers and zero internal heap pointers. | Store nodes inline in an `ArrayList<Node>` (or `ArrayList<ListNode<T>>`) Data Stack arena and link them with `long` indices (`-1` = NIL). |
| **Collection or `String` fields inside value classes** | Embedding variable-length references inside value objects would introduce hidden internal heap pointers and break flat byte-copy semantics. | Keep collections and value arenas as separate handles on Data Stacks. |
| **Appending to non-owning lists** | An `ArrayList` grows contiguously by bumping the active tip of its Data Stack; mutating an arbitrary read-only parameter list could corrupt allocations above it. | Return a new `ArrayList` on caller's `r_out`, or pass explicit ownership via `GvmArena` (which validates tip exclusivity via `VEC_RESUME_*`). |
| **Bounded concurrent growing containers** | Each simultaneously growing `ArrayList` needs its own stack tip. | Up to **32 transient scratch stacks** (`S0..S31`) + **220 confined/pooled `GvmArena`s** (`S32..S251`) per thread, plus **unlimited escaping `Arena.ofAuto()` instances** via ephemeral `S252` binding. |
| **Open polymorphism, `Object` boxing & reflection** | Without a heap or runtime object headers, the VM cannot box arbitrary dynamically loaded subclasses. | Use closed `sealed interface ... permits ...` hierarchies (inline tagged unions) and compile-time monomorphized generics (`Box<T>`, `MapSlot<K, V>`). |
| **No OS `free()` per element** | Arenas bump-allocate contiguously and wipe in $O(1)$ on `RESET`/`close()`. | `JLRBTree.remove(k)` recycles freed node slots via an inline `freeHead` free-list (constant off-heap bytes under insert/remove churn); `JLHashMap.remove(k)` uses Knuth backward-shift deletion with **zero tombstones** and immediate slot reuse. |
| **Dynamic resizing of open-addressed `HashMap`** | Built-in `HashMap<Long, Long>` is fixed-size, while generic `JLHashMap.jless` is self-resizing. | `JLHashMap.create()` starts at 16 slots and automatically **rehashes 2× at 70% load** using a slot-0 header (no upfront capacity guessing). |
| **Thread confinement on explicit arenas** | Explicit `GvmArena.open()` and pooled arenas use `Arena.ofConfined()` per thread for zero synchronization overhead. | Escaping `GvmManaged` collections use `Arena.ofAuto()`, which supports **cross-thread handoff** safely (with normal Java synchronization for concurrent mutation); structured concurrency inside `.jless` is on the roadmap. |

---

## 2. Current v0.2 `.jless` Compiler Limitations

In addition to the architectural constraints above, the current v0.2 pure-Java compiler ([`gvm/compiler/`](../compiler/JlessCompiler.java)) implements a focused subset of Java:

* **Types & primitives:** Supports `long` / `int` (`i64`), `double` (`f64`), `boolean`, `String`, `ArrayList<T>` / `List<T>`, `HashMap<Long, Long>` / `Map<Long, Long>`, `GvmArena`, `var`, and **compile-time monomorphized user-defined generics** (`class Box<T>`, `record Pair<A, B>`, `class ListNode<T>`, `class MapSlot<K, V>`, and generic static methods with inference). Not yet supported: `byte`, `short`, `char`, `float`, raw arrays `T[]` (except `String[] args` in `main` and `long[]` at the public JVM bridge), wildcards (`? extends T`), generic instance methods, or `HashMap<String, V>`.
* **OOP & type system:** No class inheritance (`extends`), `super`, `abstract` classes, `enum`s, method overloading by parameter type (constructors dispatch by arity), or mutable `static` fields.
* **Control flow & error handling:** No `throw`, `try`/`catch`, or exception objects (only `try`/`finally` for deterministic cleanup before `RESET`). No `do-while`, ternary `? :`, bitwise operators (`&`, `|`, `^`, `<<`, `>>`), or switch expressions returning values.
* **Modern Java features:** No lambdas/closures (`->` is for `switch` cases only), anonymous classes, pattern matching (`instanceof` / `switch` type patterns), or Stream API.
* **Standard library & I/O:** `.jless` code does not call arbitrary JDK libraries directly yet; regular `.java` code calls into `.jless` classes across the JVM bridge. Built-ins inside `.jless` are `ArrayList`/`List` (`.add`, `.get`, `.set`, `.size`), `HashMap`/`Map` (`.put`, `.get`, `.size`, `.remove`), `String` (`+`, `.length`, `.equals`), `GvmArena`, and `System.out.println(...)`.

---

## 3. Instance Scaling & Shipping `.class` Files

### Creating Many Instances
* **Millions of sequential instances (loops / per-request work):** Ideal case — every scope exit or `arena.reset()` wipes memory in $O(1)$, keeping peak memory equal to a single instance with `0 B` JVM heap allocation.
* **Many simultaneously live instances:** Thousands of value structs or closed containers can coexist on a Data Stack; off-heap `GvmArena`s start small (`16 KiB` auto / `64 KiB` pooled & explicit default) and **auto-grow 2×** transparently on overflow. Escaping `GvmManaged` collections (`Arena.ofAuto()`) have **no per-thread slot cap** (tested with 300+ simultaneously live `JLHashMap` instances).
* **Many simultaneously *growing* lists:** Up to **32 concurrent growing lists** on scratch stacks plus up to **220 confined/pooled `GvmArena`s** per thread (and unlimited escaping `Arena.ofAuto()` instances).
* **Many distinct generic type instantiations:** Monomorphization emits one specialized layout/method set per concrete type combination (~1–3 KB each, similar to Rust/C++).

### Shipping `.jless` Libraries in JARs
* **Concrete compiled `.jless` classes (`JLRBTree.class`, `FastStats.class`):** Standard JVM bytecode (`0xCAFEBABE`). Bundle them with `GvmRuntime.class`, `GvmArena.class`, and `GvmManaged.class` in any JAR and call them from regular OpenJDK 22+/25 apps with **no `JlessCompiler` required** (they work out-of-the-box via `Arena.ofAuto()`, and running `GvmScopeOptimizer` in the consumer build upgrades non-escaping locals to `0 B`-heap pooled arenas).
* **Reusable *generic* `.jless` templates (`ListNode<T>`, `MapSlot<K, V>`) for downstream `.jless` callers:** Because `.jless` uses compile-time monomorphization (not type erasure), downstream `.jless` modules need the `.jless` template sources (like C++ headers or Rust crates) so `JlessCompiler` can specialize them for downstream value types at build time.

---

## 4. Code Examples: Rejected vs. Zero-GC Idioms

### 4.1 Trees & Linked Lists (Generic Index Arenas vs. Recursive Pointers)

**Rejected** — recursive reference fields or embedded collections require a GC heap:
```java
static class BadNode {
    long val;
    BadNode next;          // CompileException: recursive reference field is disallowed
}
static class BadHolder {
    ArrayList<Long> items; // CompileException: value class field cannot contain collection
}
```

**Valid (Zero-GC)** — monomorphized generic `ListNode<T>` arena (`ListNode<Point>` = 24 flat bytes inline, from [`samples/mixed-java-jless/.../JLLinkedList.jless`](../../samples/mixed-java-jless/src/main/jless/com/example/zerogc/JLLinkedList.jless)):
```java
static class Point {
    long x;
    long y;
    Point(long x, long y) { this.x = x; this.y = y; }
}

static class ListNode<T> {
    T value;
    long next;
    ListNode(T value, long next) { this.value = value; this.next = next; }
}

static <T> long listLength(ArrayList<ListNode<T>> arena, long head) {
    long count = 0;
    long cur = head;
    while (cur >= 0) {
        count++;
        cur = arena.get(cur).next;
    }
    return count;
}

static <T> T headValue(ArrayList<ListNode<T>> arena, long head) {
    return arena.get(head).value; // auto-copied inline onto caller's r_out
}
```

---

### 4.2 Inner-Scope Escape vs. Constant-Memory Loops

**Rejected** — escaping an inner-scope reference to an outer variable:
```java
Box outer = new Box(1);
for (long i = 0; i < 1; i++) {
    Box inner = new Box(2);
    outer = inner; // CompileException: lifetime escape violation
}
```

**Valid (Zero-GC)** — temporaries allocated inside loops are automatically wiped in $O(1)$ via per-iteration `RESET`:
```java
long total = 0;
for (long i = 0; i < 1000; i++) {
    Pair p = new Pair(i, i * 2); // 16 bytes peak memory across all 1,000 iterations
    total += p.a + p.b;
}
```

---

### 4.3 Long-Lived Stateful Containers Across Regular Java Calls (`GvmArena`)

In `.jless` ([`JLRBTree.jless`](../../samples/mixed-java-jless/src/main/jless/com/example/zerogc/JLRBTree.jless)) — slot `0` holds `(root, size, freeHead)`:
```java
public static ArrayList<RBNode> create(GvmArena arena) {
    ArrayList<RBNode> nodes = new ArrayList<>(arena);
    nodes.add(new RBNode(0, 0, 0, -1, -1, -1)); // header: left=root, val=size, right=freeHead
    return nodes;
}

public static void insert(GvmArena arena, ArrayList<RBNode> nodes, long key, long val) { ... }
public static long lookup(GvmArena arena, ArrayList<RBNode> nodes, long key) { ... }
public static boolean remove(GvmArena arena, ArrayList<RBNode> nodes, long key) { ... } // recycles slot to freeHead
```

Called directly from regular GC Java ([`App.java`](../../samples/mixed-java-jless/src/main/java/com/example/app/App.java)) — **no `GvmArena.open()`, no `close()`, no `long root`, and `@ZeroGc` build-time verified**:
```java
@ZeroGc
static long compute(long n) {
    JLRBTree tree = JLRBTree.create(); // Local: GvmScopeOptimizer injects pooled zero-GC arena (0 B heap)
    populateTree(tree, n);             // Inter-procedural borrow-safe helper (`populateTree$gvm`) -> 0 B heap!
    tree.remove(keyToDelete);          // CLRS RB-delete + free-list slot reuse
    return tree.lookup(queryKey);
}
```
Power users who want explicit deterministic control over a shared multi-structure arena can still use `try (GvmArena arena = GvmArena.open()) { long h = JLRBTree.create(arena); ... }`.

---

### 4.4 User-Defined Generic Open-Addressed `HashMap<K, V>` & `<T> reverse`

```java
static class MapSlot<K, V> {
    long state; // 0 = EMPTY, 1 = OCCUPIED, 2 = TOMBSTONE
    K key;
    V value;
    MapSlot(long state, K key, V value) {
        this.state = state;
        this.key = key;
        this.value = value;
    }
}

static <T> ArrayList<T> reverse(ArrayList<T> src) {
    ArrayList<T> out = new ArrayList<>(); // opened directly on caller's r_out
    for (long i = src.size() - 1; i >= 0; i--) {
        out.add(src.get(i));
    }
    return out;
}
```

---

### 4.5 Polymorphism via `sealed interface` (Inline Tagged Unions)

```java
sealed interface Rule permits MultiplierRule, OffsetRule {
    long apply(long x);
}
final class MultiplierRule implements Rule {
    long factor;
    MultiplierRule(long factor) { this.factor = factor; }
    public long apply(long x) { return x * factor; }
}
final class OffsetRule implements Rule {
    long delta;
    OffsetRule(long delta) { this.delta = delta; }
    public long apply(long x) { return x + delta; }
}
```

---

## 5. Running & Inspecting Examples

```bash
# Build & run all generic collections, GvmArena tests, and CPU/memory benchmarks on HotSpot JVM
./samples/mixed-java-jless/build.sh -Xmx128m

# Build & run official-checksum CLBG binary-trees & n-body benchmarks under G1GC and ZGC
./samples/clbg/build.sh

# Run the full end-to-end test suite (pure-Java JlessCompiler, Verifier & GvmScopeOptimizer)
python3 -m unittest discover -s gvm/tests -v
```
