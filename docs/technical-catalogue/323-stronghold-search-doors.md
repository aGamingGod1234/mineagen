# Stronghold search opens doors, sees to the end of corridors, and heads for unvisited ground (#323)

- **Problem:** Inside a stronghold the bot could see only about two blocks of corridor, and it treated every shut door as a wall, so it searched its first room until time ran out.
- **Solution:** Far sight for the floor at the end of a passage, a search that heads for the least-visited ground, and doors that get opened by hand or broken with a pickaxe, then walked through.
- **Result:** Measured in model-free trials on six recorded stronghold starts, 12 minutes each: the bot walked 440 to 1,080 blocks per start (main: 0 to 205) and reached the portal room on 1 of 6 (main: 0 of 6). Too few to trust as a rate.
