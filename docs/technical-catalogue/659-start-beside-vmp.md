# #659 Start beside VMP, the busy-server mod

- **Problem:** two mods wanted the same piece of the game: ours adds a small step inside the routine that sends land to a player, the other throws the whole routine away and writes its own. The mod loader then stops the server, even when our step is marked "fine to skip".
- **Solution:** the step is optional and also ranks above the mod that replaces the routine, because the loader refuses a lower-ranked step before it looks at whether it may be skipped.
- **Result:** servers with both mods that started: 0 of 3 before, 0 of 3 with "optional" alone, 3 of 3 with the higher rank too (measured, one real start on each of 26.1.2, 26.2 and 26.3).
