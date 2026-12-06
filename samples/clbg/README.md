# Computer Language Benchmarks Game (CLBG) — Zero-GC `.jless` vs. Java (G1GC & ZGC)

Official-checksum ports of two classic **Computer Language Benchmarks Game** workloads comparing zero-GC `.jless` against standard Java on OpenJDK 25 HotSpot:

1. **`binary-trees`** ([`JLBinaryTrees.jless`](src/main/jless/com/example/clbg/JLBinaryTrees.jless)) — Classic GC torture test allocating & checking millions of short-lived binary tree nodes alongside a long-lived tree kept alive across all depth loops.
2. **`n-body`** ([`JLNBody.jless`](src/main/jless/com/example/clbg/JLNBody.jless)) — Classic 5-planet solar system `double` physics simulation using flat 56-byte inline `Body` structs and `Math.sqrt` (`FSQRT`), verifying exact 9-decimal IEEE-754 CLBG reference energies (`-0.169075164` → `-0.169087605` at `N=1,000` and `-0.169083134` at `N=5,000,000`).

## Measured Results (OpenJDK 25, `-Xmx128m`)

| Benchmark | Implementation | Avg ms | P99 ms | ProcCPU ms | JVM Heap | GCs (GC ms) | Off-Heap Peak |
|---|---|---:|---:|---:|---:|---:|---:|
| **`binary-trees` (`N=16 × 8`, G1GC)** | **`JLBinaryTrees.jless`** | **178.3** | **197.2** | **1,420** | **0 B** | **0 (0 ms)** | **6.00 MB** |
| | `Java BinaryTrees (G1GC)` | 181.9 | 190.3 | 1,570 | 2,696 MB | 57 (187 ms) | — |
| **`binary-trees` (`N=16 × 8`, ZGC)** | **`JLBinaryTrees.jless`** | **182.9** | **208.6** | **1,460** | **0 B** | **0 (0 ms)** | **6.00 MB** |
| | `Java BinaryTrees (ZGC)` | 167.7 | 172.1 | 2,030 | 3,595 MB | 359 (757 ms) | — |
| **`n-body` (`N=5M × 5`, G1GC/ZGC)** | **`JLNBody.jless`** | **971.1** | **971.4** | **4,850** | **0 B** | **0 (0 ms)** | **0.00 MB** |
| | `Java NBody` | 734.0 | 739.5 | 3,690 | 0 B | 0 (0 ms) | — |

## Run

```bash
# Default: runs both G1GC (-Xmx128m) and ZGC (-Xmx128m) comparisons at N=16 (binary-trees) and N=5,000,000 (n-body)
bash samples/clbg/build.sh

# Or pass custom JVM flags / sizes:
bash samples/clbg/build.sh -XX:+UseG1GC -Xmx256m
```
