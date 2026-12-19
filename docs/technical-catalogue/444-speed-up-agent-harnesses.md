# PR #444 — Speed up practice-room, checkpoint-batch, decision-eval, and replay harnesses

## Cutting idle VM burn and scheduling tail in large practice-room batches

- **Problem:** Large practice-room benchmarks using `--valid` top-ups held every idle machine open until the last busy machine finished, and scheduled all `c1` copies before any `c2` copy so the slowest rooms trailed at the end.
- **Solution:** Capped retained idle workers to the maximum number of pending top-ups that can still be spawned, and flipped `planBenchmark` to launch all copies of the longest rooms first.
- **Result:** Simulated benchmark makespan drops by 4.2 to 13.7 minutes across 60 to 200 VMs (estimated from room duration profiles) and eliminates idle VM tail retention; `checkpoint-batch-signals.test.mjs` dropped from 3.29 s to 1.37 s locally (measured).

## Parallelizing checkpoint-batch VM lifecycle and decision-eval orchestration

- **Problem:** Checkpoint batches created, prepared, launched, and retired VMs sequentially and packed arm bundles with single-threaded gzip, while decision-eval runs resolved builds and queried providers serially and retried non-retryable `no-rubric` rows through double wait loops.
- **Solution:** Parallelized VM lifecycle steps, switched arm archives to `zstd` (with `gzip` fallback), parallelized decision-eval build resolution, provider choices, and judge calls, and restricted judge-wait retries to retryable judge errors.
- **Result:** Arm archive transfers shrink from 17.58 MB to 2.49 MB (measured locally on the repository bundle); the full coordinator suite runs in 28.94 s locally on Node 24 and ~16 s per CI shard on Node 22 (measured).
