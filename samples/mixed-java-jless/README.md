# Mixed Java + `.jless` Sample Project

This sample demonstrates how to mix **zero-GC `.jless` classes** and **standard GC `.java` classes** in the same JVM project, with standard Java packages and gradual file-by-file migration.

## Layout

```text
samples/mixed-java-jless/
├── build.sh                  # Zero-dependency build & run script (OpenJDK 22+/25)
├── build.gradle.kts          # Gradle Kotlin DSL build wiring compileJless -> compileJava
├── settings.gradle.kts
├── pom.xml                   # Maven build wiring JlessCompiler into generate-sources
└── src/main/
    ├── jless/com/example/zerogc/
    │   ├── FastStats.jless         # Zero-GC ArrayList, HashMap, String & sealed interface kernel
    │   ├── ArrayList.jless         # User-defined generics: Box<T>, Pair<A,B>, <T> reverse/wrapFirst
    │   ├── LinkedList.jless        # User-defined generic LinkedList on ListNode<T> arena
    │   ├── HashMap.jless           # User-defined generic open-addressed HashMap on MapSlot<K,V>
    │   └── RBTree.jless            # Zero-GC Red-Black Tree (0 B JVM heap alloc)
    └── java/com/example/app/
        └── App.java                # Regular Java app + CPU/memory benchmarks vs. JDK collections
```

## How It Builds

1. **`JlessCompiler`** scans `src/main/jless/` recursively, reads each file's `package` declaration (`com.example.zerogc`), runs the load-time GVM region/lifetime verifier, and emits standard JVM `.class` binaries into `build/classes/com/example/zerogc/*.class`.
2. `--emit-stubs` optionally writes lightweight `.java` API stubs (`build/generated-stubs/`) for IDE autocomplete and two-phase builds.
3. **`javac`** compiles `src/main/java/com/example/app/App.java` with `build/classes` on its classpath — no `javac` plugins or patches needed.
4. **`java`** runs `com.example.app.App` on HotSpot with `gvm.runtime.GvmRuntime` providing off-heap `MemorySegment` Data Stacks.

## Run Immediately (No Gradle/Maven Required)

```bash
./samples/mixed-java-jless/build.sh
```

Or with Gradle / Maven (if installed):

```bash
cd samples/mixed-java-jless
gradle run
# or:
mvn compile exec:java -Dexec.mainClass=com.example.app.App
```
