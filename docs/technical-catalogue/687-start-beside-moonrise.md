# #687 Start beside Moonrise, the big-server mod

- **Problem:** two mods can both want to change the same step of the game. When each replaces it outright, the server refuses to start, and the player sees only a long error.
- **Solution:** our mod now wraps such steps instead of replacing them, so any number of mods can sit on the same one.
- **Result:** servers beside Moonrise that start: 0 of 3 before, 3 of 3 after (measured, one start for each game version).
