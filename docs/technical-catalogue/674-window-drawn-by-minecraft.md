# #674 Control center: the 3D window is drawn by Minecraft itself

- **Problem:** the window on a bot was painted by our own simple drawing. It was always bright, showed no mobs, and was clearly off in 42% of the picture against the game.
- **Solution:** Minecraft's own renderer draws the window from a second camera, and it is only given blocks, light and mobs the bot could have seen.
- **Result:** 42% to 1.3% of the picture clearly off (measured, 33 places). The cost rose from 0.29 to 0.42 ms a frame with a walking bot (measured, no graphics card).
