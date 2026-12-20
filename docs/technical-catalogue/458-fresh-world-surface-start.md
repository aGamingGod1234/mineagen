# #458 Start fresh-world games on the surface: read the world spawn only after the server saves it

- **Problem:** after a harness speed-up, 4 of 10 games from scratch started the bot inside stone 60 to 100 blocks underground, where it suffocated in seconds. The launcher read the world's spawn from the save file during the split second when the file still held a blank spawn of (0, 0, 0).
- **Solution:** the launcher now has the server save the world and waits for it to confirm before reading the spawn, and it refuses to summon the bot where its head would be inside a solid block.
- **Result:** in 32 fresh random worlds per side (measured, start-up only), the bot started at y 0 in 28 of 32 with the old steps and 0 of 32 with the new ones. On the game machines the old rate was 4 of 10 games (measured, 20 Dec round).
