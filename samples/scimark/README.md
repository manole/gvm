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
| **FFT (1024)** | 3,209.0 | 3,731.8 | 0.86× | 132.70 | 114.11 | 0 B |
| **SOR (100×100)** | 1,598.9 | 2,895.2 | 0.55× | 73.56 | 40.62 | 0 B |
| **MonteCarlo** | 1,902.0 | 3,043.0 | 0.63× | 21.03 | 13.14 | 0 B |
| **Sparse (1000)** | 1,246.2 | 3,390.8 | 0.37× | 120.36 | 44.24 | 0 B |
| **LU (100×100)** | 2,084.9 | 9,666.0 | 0.22× | 127.90 | 27.59 | 0 B |
| **Composite** | **2,008.2** | **4,545.4** | **0.44×** | — | — | **0 B** (vs 1.72 MB) |

### Large (Out-of-Cache SciMark 2.0)

| Kernel | `.jless` MFLOPS | Java MFLOPS | Ratio | `.jless` ms | Java ms | `.jless` Heap |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| **FFT (65536)** | **1,971.7** | 1,701.2 | **1.16×** | **218.04** | 252.71 | 0 B |
| **SOR (500×500)** | 1,495.0 | 2,303.8 | 0.65× | 79.95 | 51.88 | 0 B |
| **MonteCarlo** | 1,875.9 | 2,948.6 | 0.64× | 21.32 | 13.57 | 0 B |
| **Sparse (50000)** | 1,354.6 | 3,305.0 | 0.41× | 110.74 | 45.39 | 0 B |
| **LU (250×250)** | 2,187.8 | 15,981.5 | 0.14× | 119.03 | 16.29 | 0 B |
| **Composite** | **1,777.0** | **5,248.0** | **0.34×** | — | — | **0 B** (vs 46.23 MB) |

## Run

```bash
bash samples/scimark/build.sh
```
