# Mixed Java + `.jless` Sample Project

This sample demonstrates how to mix **zero-GC `.jless` classes** and **standard GC `.java` classes** in the same JVM project, featuring:
* **User-defined monomorphized generics** (`Box<T>`, `Pair<A, B>`, `ListNode<T>`, `MapSlot<K, V>`, and generic static methods)
* **Automatic Zero-GC Memory Management (`GvmScopeOptimizer`, `GvmManaged` & `@ZeroGc`):** Regular Java calls `JLRBTree.create()` / `JLHashMap.create()` with **no `GvmArena.open()`, no `close()`, no `long root`, and no upfront capacity guessing** (and the `JL` prefix avoids import clashes with `java.util.*`). `JLRBTree` supports `remove()` with free-list slot reuse; `JLHashMap` auto-rehashes 2× with zero-tombstone backward-shift deletion. `GvmScopeOptimizer` rewrites non-escaping locals and borrow-safe helpers (`populateTree$gvm`) onto pooled zero-GC arenas (`0 B` JVM heap), enforces `@ZeroGc` at build time, and leaves escaping instances on `Arena.ofAuto()`.
* **Dynamic 32-stack scratch pool** (`JLArrayList.partitionTwelveBuckets` growing 12 lists concurrently)
* **6 CPU & memory benchmarks** comparing `.jless` vs. standard JDK collections on HotSpot OpenJDK 25

## Layout

```text
samples/mixed-java-jless/
├── build.sh                        # Zero-dependency build & run script (OpenJDK 22+/25)
├── build.gradle.kts                # Gradle Kotlin DSL build wiring compileJless -> compileJava -> optimizeGvmScopes
├── settings.gradle.kts
├── pom.xml                         # Maven build wiring JlessCompiler & GvmScopeOptimizer
└── src/main/
    ├── jless/com/example/zerogc/
    │   ├── FastStats.jless         # Zero-GC ArrayList, HashMap, String & sealed interface kernel
    │   ├── JLArrayList.jless       # User-defined generics (Box<T>, Pair<A,B>, <T> reverse) + 12-stack pool demo
    │   ├── JLLinkedList.jless      # User-defined generic LinkedList on ListNode<T> arena
    │   ├── JLHashMap.jless         # Auto-rehashing generic HashMap on MapSlot<K,V> + zero-tombstone remove
    │   └── JLRBTree.jless          # Self-contained Red-Black Tree + free-list remove + GvmManaged API
    └── java/com/example/app/
        └── App.java                # Regular Java app + 6 CPU/memory benchmarks vs. JDK collections
```

## How It Builds

1. **`JlessCompiler`** scans `src/main/jless/` recursively, reads each file's `package` declaration (`com.example.zerogc`), monomorphizes generics, runs `Verifier.verifyModule`, and emits standard JVM `.class` binaries (including `GvmManaged` arena-free factories & instance methods) into `build/classes/com/example/zerogc/*.class`.
2. `--emit-stubs` writes lightweight `.java` API stubs (`build/generated-stubs/`) for IDE autocomplete and two-phase builds.
3. **`javac`** compiles `src/main/java/com/example/app/App.java` with `build/classes` on its classpath — no `javac` plugins or patches needed.
4. **`GvmScopeOptimizer`** analyzes compiled `.java` bytecode using JDK 25's `java.lang.classfile` API, performs inter-procedural borrow-safe helper synthesis (`populateTree$gvm`), verifies `@ZeroGc` methods, and scalar-replaces non-escaping `JLRBTree`/`JLHashMap` locals onto pooled zero-GC arenas (`0 B` heap) while leaving escaping instances on `Arena.ofAuto()`.
5. **`java`** runs `com.example.app.App` on HotSpot with `gvm.runtime.{GvmRuntime, GvmArena, GvmManaged, ZeroGc}` providing auto-growing off-heap `DirectByteBuffer` Data Stacks.

## Run Immediately (No Gradle/Maven Required)

```bash
./samples/mixed-java-jless/build.sh
./samples/mixed-java-jless/build.sh -Xmx128m
```

Or with Gradle / Maven (if installed):

```bash
cd samples/mixed-java-jless
gradle run
# or:
mvn compile exec:java -Dexec.mainClass=com.example.app.App
```
