# #458 Start fresh-world games on the surface: read the world spawn only after the server saves it

- **Problem:** after a harness speed-up, 4 of 10 games from scratch started the bot inside stone 60 to 100 blocks underground, where it suffocated in seconds. The launcher read the world's spawn from the save file during the split second when the file still held a blank spawn of (0, 0, 0).
- **Solution:** the launcher now has the server save the world and waits for it to confirm before reading the spawn, and it refuses to summon the bot where its head would be inside stone or other burying terrain.
- **Result:** measured with start-up-only checks, no games played. Through the real launcher on the game machines, the bot started at y 0 in 7 of 10 fresh worlds with the old steps and 0 of 40 with the new ones. On one local machine it was 28 of 32 against 0 of 32. The 20 Dec round of real games had 4 of 10 buried.
