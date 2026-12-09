# L3 Price-Time Priority Limit Order Book — Zero-GC `.jless` vs. Java (G1GC & ZGC)

Full L3 Price-Time Priority (FIFO) exchange matching engine comparing auto-scoped `@ZeroGc` [`JLLimitOrderBook.jless`](src/main/jless/com/example/orderbook/JLLimitOrderBook.jless) against standard Java (`TreeMap` + `HashMap` + doubly-linked `Order` FIFO queues) in [`OrderBookRunner.java`](src/main/java/com/example/orderbook/OrderBookRunner.java).

* **Features:** Bid/Ask Red-Black Tree price levels, O(1) order-ID hash index with Knuth backward-shift deletion (0 tombstones), O(1) doubly-linked FIFO matching & cancellation, cached O(1) `bestBid`/`bestAsk`, O(1) free-list slot recycling (64-byte cache-line slots), and exact 7-way book verification (`trades`, `volume`, `notional`, `cancels`, `resting`, `bestBid`, `bestAsk`).

## Measured Results (`OpenJDK 25.0.5.1`, `-Xmx128m`)

### Throughput & GC Pressure (`1,000,000` events × 5 runs = `5.0M` orders)

| GC Mode | Implementation | Orders/sec | Avg ms | ThrCPU ms | ProcCPU ms | JVM Heap | GCs (GC ms) | Off-Heap Peak |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **G1GC** | **`JLLimitOrderBook (@ZeroGc)`** | 13,484,051 | 74.2 | 369.7 | 370.0 | **0 B** | **0 (0)** | **9.43 MB** |
| | `Java LimitOrderBook (GC)` | **20,906,927** | **47.8** | **221.6** | **250.0** | 356.62 MB | 5 (14) | — |
| **ZGC** | **`JLLimitOrderBook (@ZeroGc)`** | **15,891,861** | **62.9** | **313.7** | **310.0** | **0 B** | **0 (0)** | **9.43 MB** |
| | `Java LimitOrderBook (GC)` | 15,297,589 | 65.4 | 319.8 | 600.0 | 400.57 MB | 96 (306) | — |

### Per-Order Latency Distribution (`500,000` orders, in µs)

| GC Mode | Implementation | P50 µs | P99 µs | P99.9 µs | P99.99 µs | **Max µs** | GCs |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| **G1GC** | **`JLLimitOrderBook (@ZeroGc)`** | 0.090 | 0.302 | 0.423 | 2.256 | **7.28** | **0** |
| | `Java LimitOrderBook (GC)` | **0.051** | **0.190** | **0.303** | **0.972** | 1,417.00 | 1 |
| **ZGC** | **`JLLimitOrderBook (@ZeroGc)`** | 0.079 | **0.294** | **0.418** | **2.580** | **138.75** | 4 |
| | `Java LimitOrderBook (GC)` | **0.074** | 0.396 | 0.826 | 4.571 | 176.00 | 19 |

## Run

```bash
bash samples/orderbook/build.sh
```
