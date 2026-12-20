# #505 Play a room batch under a test card and stop at its verdict


- **Problem:** A practice-room A/B played every copy it listed, even after the answer was plain. A fix that worked in 11 of 11 pairs still played 49, and the cloud machines billed for all of it.
- **Solution:** The batch plays under a test card. It plays rooms copy by copy across the set, judges after each room comes home, and stops starting rooms once the verdict is in.
- **Result:** Estimated from replays of recorded batches, not a live run: 54-81% fewer room copies on the four recorded room A/Bs, at the same 5% false-pass rate.

