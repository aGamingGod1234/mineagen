# #352 Keep a whole long game's death causes and decision records, and log every gap

- **Problem:** A long game's decision diary kept only its last ~2 hours (12 MiB per bot). Deaths whose trace row had rotated away read "unknown", and nothing recorded what was lost.
- **Solution:** A run-long budget for the diary, and rows inside the diary that name every rotated-away, pruned or dropped stretch. Both death scorers now read the journal that keeps death rows for the whole game.
- **Result:** Diary capacity per bot went from 12 MiB (about 2 hours at the measured 4 to 6.5 MiB/hour) to 128 MiB (about 20 hours at the peak rate). That is measured from an archived 2-hour game and computed for the cap. Journal-only deaths now score their cause instead of "unknown" (tests). No full-game run has been done with it yet.
