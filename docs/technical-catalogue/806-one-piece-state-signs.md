# #806 Draw each bot's state sign as one piece

- **Problem:** Opening the bots' control page made every frame slower, and much more so with each extra bot, because every little state icon was drawn as 60 to 80 separate strips that the game compares with everything already on screen.
- **Solution:** Each icon is handed to the game as a single piece that contains all its strips.
- **Result:** Drawing the page with 8 bots fell from 2.06 to 1.04 ms a frame, and with 16 bots from 3.50 to 1.27 ms (measured in the real game, 5 runs each way); 4,000 icons compared dot by dot, 0 different.
