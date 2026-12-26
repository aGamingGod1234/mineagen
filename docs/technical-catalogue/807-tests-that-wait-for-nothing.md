# #807 Cut junk tests and halve the slowest Windows test job

- **Problem:** The Windows tests took four and a half minutes, mostly waiting for the disk. Saving the bot's memory safely means forcing each write onto the physical disk, and the tests do that thousands of times.
- **Solution:** Tests skip only that last step. The tests that act out a power cut bring their own disk, so a forgotten flush is still caught.
- **Result:** Slowest Windows test job 271 s to 138 s, summed test time 1,574 s to 919 s (measured, 10 runs each, medians). No failures in either set.

- **Problem:** With 7,700 tests, nobody could say which ones would notice if the code broke.
- **Solution:** Make every function do nothing, run all the tests, and read the ones that still pass.
- **Result:** 98% of the Node tests failed as they should (7,309 of 7,465, measured). Among the 156 left were 7 tests that CI had never run.
