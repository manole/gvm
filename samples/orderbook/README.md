# L3 Price-Time Priority Limit Order Book — Zero-GC `.jless` vs. Java (G1GC & ZGC)

Full L3 Price-Time Priority (FIFO) exchange matching engine comparing auto-scoped `@ZeroGc` [`JLLimitOrderBook.jless`](src/main/jless/com/example/orderbook/JLLimitOrderBook.jless) against standard Java (`TreeMap` + `HashMap` + doubly-linked `Order` FIFO queues) in [`OrderBookRunner.java`](src/main/java/com/example/orderbook/OrderBookRunner.java).

* **Features:** Bid/Ask Red-Black Tree price levels, O(1) order-ID hash index with Knuth backward-shift deletion (0 tombstones), O(1) doubly-linked FIFO matching & cancellation, cached O(1) `bestBid`/`bestAsk`, O(1) free-list slot recycling (64-byte cache-line slots), and exact 7-way book verification (`trades`, `volume`, `notional`, `cancels`, `resting`, `bestBid`, `bestAsk`).

## Measured Results (`OpenJDK 25.0.5.1`, `-Xmx128m`)

### Throughput & GC Pressure (`1,000,000` events × 5 runs = `5.0M` orders)

| GC Mode | Implementation | Orders/sec | Avg ms | ThrCPU ms | ProcCPU ms | JVM Heap | GCs (GC ms) | Off-Heap Peak |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| **G1GC** | **`JLLimitOrderBook (@ZeroGc)`** | 17,094,412 | 58.5 | 291.4 | 290.0 | **0 B** | **0 (0)** | **9.43 MB** |
| | `Java LimitOrderBook (GC)` | **22,692,686** | **44.1** | **208.0** | **240.0** | 356.62 MB | 5 (11) | — |
| **ZGC** | **`JLLimitOrderBook (@ZeroGc)`** | 15,965,626 | 62.6 | 302.2 | **310.0** | **0 B** | **0 (0)** | **9.43 MB** |
| | `Java LimitOrderBook (GC)` | **18,713,686** | **53.4** | **252.1** | 510.0 | 400.57 MB | 94 (338) | — |

### Per-Order Latency Distribution (`500,000` orders, in µs)

| GC Mode | Implementation | P50 µs | P99 µs | P99.9 µs | P99.99 µs | **Max µs** | GCs |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| **G1GC** | **`JLLimitOrderBook (@ZeroGc)`** | 0.075 | 0.255 | 0.361 | 2.288 | **129.69** | **0** |
| | `Java LimitOrderBook (GC)` | **0.047** | **0.170** | **0.263** | **0.874** | 1,483.43 | 1 |
| **ZGC** | **`JLLimitOrderBook (@ZeroGc)`** | 0.069 | **0.249** | **0.380** | **5.470** | **48.48** | **0** |
| | `Java LimitOrderBook (GC)` | **0.054** | 0.320 | 0.692 | 6.216 | 187.33 | 19 |

## Run

```bash
bash samples/orderbook/build.sh
```
