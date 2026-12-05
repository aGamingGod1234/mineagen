# #367 The bot keeps its water bucket on the hotbar in the End, so pillar knock-offs are caught

- **Problem:** The bot carried a water bucket to break its falls, but building a pillar while holding it quietly swapped the bucket into the backpack, where the fall catch can't reach it. The next knock-off from the pillar was a 22-block fall.
- **Solution:** Blocks the bot swaps in for building now go to an empty or plain slot and never replace the water bucket.
- **Result:** In a pillar knock-off room, throws caught went from 0 of 12 to 12 of 12, and damage per throw from 19.4 to 0.4 health (measured, 24 throws on one test machine).
