# Pull request 586: Forget ore, chests and water that are no longer there

- **Problem:** The bot remembered water it had already picked up and could count on it later.
- **Solution:** A scoop is recognised from the bucket and the changed block, and removes that one source from memory.
- **Result:** Replaying the same recorded observations, false water places fell from 4 of 4 to 0 of 4. All 4 flowing-water controls still passed. Measured by replay, not in live games.
