# #392 mine_vein picks up the ore it just mined before it hands back

- **Problem:** The bot mined iron and walked away before the drops reached it, so it left about a third of its iron on the ground.
- **Solution:** The mining action now finishes by walking to the drops it saw its own blocks let fall and picking them up. It skips any drop sitting over lava.
- **Result:** All 3 iron kept in 9 of 10 practice games, against 4 of 10 before. Raw iron kept went from 21 to 27 of 30, and the median trip to camp took about a second longer. These numbers come from 10 AI room games per side. In the scripted fixture, the bot held all of its ore at hand-back in 9 of 10 runs, against 0 of 10 before.
