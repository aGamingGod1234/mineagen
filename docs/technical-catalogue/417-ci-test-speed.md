# #417 Speed up CI mixin target, Java core, and coordinator test checks without dropping coverage

- **Problem:** Checking mixin targets against three Minecraft 26.x drops launched a fresh `javap` process for every target class and superclass, burning about 25 s per drop in CI (74 s per push) and nearly a minute locally.
- **Solution:** Read class headers, supertypes, methods and field descriptors straight from each JAR's compiled `.class` files in Python, keeping the same checks and diagnostics with zero subprocesses.
- **Result:** Mixin target checking fell from 58.35 s to under 0.3 s locally, and the three Minecraft target build/check steps in CI fell from 181-202 s to 96-124 s each (measured across GitHub Actions runs before and on PR #417).

- **Problem:** The Java core verification suite ran 65-75 s five times per push, and profiling showed one 59.2-million-block ray check plus 600,000 single-threaded sight comparisons in a hash map accounted for almost half the suite.
- **Solution:** Moved the random sight scenes onto a flat array in parallel, replaced the hash map lookup on the long ray with a direct coordinate check and paired reference/blocker traces in parallel, and overlapped three isolated heavy checks with the main verification pass.
- **Result:** All 678,659 assertions still run; `Java core (Linux)` in CI dropped from 147 s median to 88 s (-40%), and combined PR CI runner time dropped from 29.74 to 24.34 runner-minutes (-18.2%, measured on GitHub Actions).
