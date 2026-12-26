# PR #816: A trip waits for the land ahead instead of stopping the server

**Problem:** Each time an AI player arrived in unexplored land, the whole Minecraft server froze for 1 to 2 seconds. Its first look ahead touched land the game was still building, and the game stops for everyone until that land is done.

**Solution:** The AI player now looks only as far as finished land and waits a moment for the rest, like a person waiting for the world to load. The waiting time is given back to its task.

**Result:** Measured on a test server at normal speed, three runs a side: the longest freeze per run went from 994 to 2,000 ms down to 64 to 87 ms with one bot, and from 4,644 to 17,388 ms down to 39 to 78 ms on a slow disk. Freezes over 0.2 seconds went from 203 to 0 across 180 arrivals a side.
