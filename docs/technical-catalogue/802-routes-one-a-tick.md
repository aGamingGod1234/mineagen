# #802: Write bots' walked routes one a tick after an autosave

- **Problem:** Every 5 minutes the game saves the world, and the mod wrote down the walked routes of all its bots in that same moment. With 16 bots that had walked far, this took longer than the game has for one step.
- **Solution:** The routes now wait in line and one is written per step. When the game is about to stop or pause, everything is written at once, as before.
- **Result:** The longest piece of work for 16 bots fell from 14.2 to 2.1 ms at 8,000 footsteps, and from 70.5 to 7.9 ms at the most a file holds (measured, middle of 5 runs a side on a noisy machine). One bot gains nothing. A crash can lose up to 0.8 s more of a route.
