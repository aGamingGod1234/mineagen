# #450 Reclaim a dropped crafting table in the Nether, on by default

- **Problem:** In the Nether, a bot with a full pack that broke its crafting table could not pick it back up, walked off without it, and later could not craft a new pickaxe.
- **Solution:** After such a break, if it is safe, the bot throws away one spare stack of netherrack and picks up the exact table it just dropped.
- **Result:** Measured in 20 paired practice runs: the table was kept 0/20 times with the feature off and 20/20 with it on, with no deaths either way. Not yet measured in full games.
