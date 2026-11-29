# Keep the blaze spawner bunker roofed and walk kill spots for rods (#322)

- **Problem:** in some fortresses the bot's bunker by the blaze spawner had no roof. Blazes shot down into it and broke its shield in about 3 minutes, and the bot died inside.
- **Solution:** while holding the bunker the bot checks the block over its head and rebuilds the roof if it is missing. If the shield breaks anyway, it walls in and asks for a new one instead of fighting on. Between waves it walks to where its kills fell to pick up their rods.
- **Result:** measured in practice rooms, one run per start in each arm. Deaths at the spawner fell from 3 in 10 starts to 0 in 17. Rods kept per start rose from 2.5 to 4.9 on average. Starts with all 7 rods: 2 of 10 before, 2 of 7 after, so the 7-rod bar is not met yet.
