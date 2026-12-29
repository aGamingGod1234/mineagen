# #778 Save only what changed in what the bot has seen

- **Problem:** After every action the bot saved everything it had seen, about 290 KB each time, although 94% of it was the same as in the save before. Saving less often would have lost the last seconds in a crash.
- **Solution:** A save now adds one short line with only what changed, and the whole is written again only when those lines reach 1 MB. A crash in the middle of a line leaves the save before it.
- **Result:** 198 MB an hour down to 14 (measured by playing one recorded three-hour game, 2,048 saves, through the old and the new way). At 223 points in that game a new start found exactly the same memory both ways. With the shorter tag lists of #709 before it, the same file went from 703 MB an hour to 14.
