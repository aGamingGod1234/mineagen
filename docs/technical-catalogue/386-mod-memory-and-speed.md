# #386 Reduce memory and CPU overhead across all eight Minecraft mod domains

- **Problem:** Every server tick, the durable action journal copied its full map of up to 4,096 actions and scanned all entries to detect duplicate steps, evict acknowledged records, and build tick groups.
- **Solution:** Added O(1) secondary indices for provenance, agent keys, and acknowledged eviction order alongside a delta-only staged override map so tick flushes touch only entries changed during that tick.
- **Result:** Measured on a 2,000-entry journal microbenchmark: tick cycle time fell from 785 us to 11.0 us (71.6x faster) and per-tick allocations fell from 222 KB to 4.8 KB (46.2x less).

- **Problem:** Oversized observation messages ran binary searches that re-serialized the entire 65 KB JSON tree through Gson dozens of times to find how many blocks or landmarks fit the wire limit.
- **Solution:** Added a direct UTF-8 byte counter and frame encoder matching Gson's wire output byte-for-byte, paired with an O(N) incremental wire-budget fitter that tracks exact per-element byte sizes instead of re-measuring the whole tree on each probe.
- **Result:** Measured on oversized observation microbenchmarks: fitting time dropped from 2.90 ms to 0.62 ms (4.7x faster including test `deepCopy`), frame encoding dropped from 148 us / 89 KB to 48 us / 30 KB (3.1x faster, 3.0x less allocation), and size probing dropped from 90 us / 37 KB to 40 us / 6.1 KB (6.1x less allocation).

- **Problem:** The pathfinder, walked-route graph, and world-mutation tracker stored boxed Java objects per block and searched through solid walls or full-graph maps on every query, burning both heap and GC bandwidth across long runs.
- **Solution:** Replaced boxed maps and node records with primitive Structure-of-Arrays tables, primitive binary heaps, compact per-section chunk bitsets, reusable generation-stamped scratch buffers, and early drop-shaft/wall exits.
- **Result:** Measured on microbenchmarks: `WalkedRoute` retained heap dropped 6.7x (656 KB to 98 KB) with 4,058x lower per-path allocation (274 KB to 67 B); `WorldMutationRevisions` heap dropped 5.8x (55 KB to 9.5 KB) with zero allocation per call and 3.7x-6.4x faster lookups; `LocalPathfinder.Search` retained heap dropped 2.9x (162 KB to 55 KB) with 2.2x faster 40x40 maze solves.
