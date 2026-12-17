# PR #433: Optimize hot paths across the Node coordinator, Java perception, sight, and pathfinding

## Eliminating multi-second coordinator stalls in streaming logs and turn recording

- **Problem:** When the model streamed reasoning or returned a large turn, the Node coordinator froze for up to 1.5 seconds because it re-sanitized the entire text on every token and re-ran secret redaction across the whole capture up to eight times while shrinking it.
- **Solution:** Streaming reasoning chunks are buffered and sanitized lazily only when read or closed, and turn captures scan environment secrets once and shrink already-redacted text in one pass.
- **Result:** Measured on synthetic benchmarks: streaming 200 reasoning deltas dropped from 60.53 ms to 0.020 ms (about 2,980x faster), and recording an oversized turn dropped from 1,509.08 ms to 5.44 ms (about 277x faster).

## Zero-allocation flat-ground pathfinding and single-pass sight raycasts

- **Problem:** Every flat step the pathfinder considered re-checked twelve collision bounding boxes to ask if it needed a jump, and every clear sight ray ran a second full voxel march just to check for lava, while behind-the-back sight checks still tested all sample points and block shapes.
- **Solution:** Cached a full-block bit alongside each navigation cell so flat full-block steps answer `requiresJump` in one lookup, hooked into Minecraft's existing fluid pass during the first raycast to skip the second lava ray when no lava was crossed, and added a bounding-sphere view-cone reject for cells behind the eye.
- **Result:** Measured on microbenchmarks: 1,000 flat `requiresJump` checks dropped from 687.5 us to 9.9 us (about 69x faster), cached maze pathfinding dropped from 1.17 ms to 0.26 ms (about 4.5x faster), behind-the-eye `seesCell` checks dropped from 124.6 us to 3.1 us (about 40x faster), and visible-air `seesCell` checks dropped from 48.9 us to 20.9 us (about 2.3x faster).
