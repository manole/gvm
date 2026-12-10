# NIST SciMark 2.0 / SPECjvm2008 `scimark.*` — Zero-GC `.jless` vs. Standard Java

Exact-checksum ports of all 5 kernels from **NIST SciMark 2.0** (embedded in **SPECjvm2008** as `scimark.fft`, `scimark.sor`, `scimark.monte_carlo`, `scimark.sparse`, `scimark.lu`):

1. **`FFT`** — 1D Radix-2 Cooley-Tukey Forward + Inverse FFT (`Math.sin`, `Math.cos`, `Math.sqrt`)
2. **`SOR`** — Jacobi Successive Over-Relaxation on an `N×N` grid
3. **`MonteCarlo`** — Pi estimation using the exact SciMark Marsaglia lagged-Fibonacci RNG (`seed=113`)
4. **`SparseCompRow`** — Compressed Sparse Row (CSR) sparse matrix-vector multiply
5. **`LU`** — Dense LU factorization with partial pivoting (`Math.abs`)

## Measured Results (OpenJDK 25, `-Xmx256m`, All Checksums Exact Match)

### Small (Standard SciMark 2.0)

| Kernel | `.jless` MFLOPS | Java MFLOPS | Ratio | `.jless` ms | Java ms | `.jless` Heap |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| **FFT (1024)** | **4,688.7** | 3,622.0 | **1.29×** | **90.82** | 117.57 | 0 B |
| **SOR (100×100)** | **2,485.0** | 2,097.9 | **1.18×** | **47.33** | 56.06 | 0 B |
| **MonteCarlo** | 1,919.1 | 2,972.3 | 0.65× | 20.84 | 13.46 | 0 B |
| **Sparse (1000)** | 1,125.1 | 3,809.1 | 0.30× | 133.32 | 39.38 | 0 B |
| **LU (100×100)** | 5,974.5 | 9,507.2 | 0.63× | 44.63 | 28.05 | 0 B |
| **Composite** | **3,238.5** | **4,401.7** | **0.74×** | — | — | **0 B** (vs 1.72 MB) |

### Large (Out-of-Cache SciMark 2.0)

| Kernel | `.jless` MFLOPS | Java MFLOPS | Ratio | `.jless` ms | Java ms | `.jless` Heap |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| **FFT (65536)** | **2,260.3** | 1,677.1 | **1.35×** | **190.21** | 256.34 | 0 B |
| **SOR (500×500)** | **2,305.0** | 2,206.6 | **1.04×** | **51.85** | 54.16 | 0 B |
| **MonteCarlo** | 1,873.2 | 2,967.9 | 0.63× | 21.35 | 13.48 | 0 B |
| **Sparse (50000)** | 1,730.4 | 3,929.9 | 0.44× | 86.69 | 38.17 | 0 B |
| **LU (250×250)** | 6,726.1 | 16,593.8 | 0.41× | 38.72 | 15.69 | 0 B |
| **Composite** | **2,979.0** | **5,475.1** | **0.54×** | — | — | **0 B** (vs 46.23 MB) |

## Run

```bash
bash samples/scimark/build.sh
```
