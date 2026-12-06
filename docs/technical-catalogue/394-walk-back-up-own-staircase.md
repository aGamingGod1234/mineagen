# #394 The bot walks back up the staircase it dug

- **Problem:** After digging a staircase down to ore, the bot could not walk back up its own stairs: 0 of 19 blocks.
- **Solution:** The stairs now spiral so their steps survive, the bot trusts the ground its own footsteps proved, and a step counts as reached only once the bot lands on it, not halfway through the jump.
- **Result:** Climbed all 19 blocks back up in 20 of 20 runs, against 0 of 20 before (measured, 2 practice rooms x 10 runs per side). 19 other movement rooms unchanged at 57/57. Digging down is about 11% slower (measured, 53 to 59 game seconds for 20 blocks).
