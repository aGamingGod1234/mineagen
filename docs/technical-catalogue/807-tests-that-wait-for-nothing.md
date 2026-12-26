# #807 Cut redundant tests and speed up inbox checks

- **Problem:** The Windows tests took four and a half minutes, mostly waiting for the disk. Saving the bot's memory safely means forcing each write onto the physical disk, and the tests do that thousands of times.
- **Solution:** Large inbox fixtures can skip flushes while building a backlog. The power-cut tests track which files would be lost and run the two recovery paths in parallel. Restarted bots and reopened inboxes still flush to disk.
- **Result:** The two recovery paths each survived 234 simulated cut points in an offline run. An earlier experiment that skipped flushes throughout the suite reduced the slowest Windows job from 271 s to 138 s and total test time from 1,574 s to 919 s (medians of 10 runs each). Windows timings for the narrower change remain unmeasured.

- **Problem:** With 7,700 tests, nobody could say which ones would notice if the code broke.
- **Solution:** Make every function do nothing, run all the tests, and read the ones that still pass.
- **Result:** 98% of the Node tests failed as they should (7,309 of 7,465, measured). Among the 156 left were 7 tests that CI had never run.
