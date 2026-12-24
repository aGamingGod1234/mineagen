# #625 A window on the bot and the blocks around it

- **Problem:** We wanted a live look at the bot in its surroundings inside a menu, but a second camera would draw the whole world twice every frame, and it would show caves and ores the bot has never seen.
- **Solution:** While the screen is open the game copies the blocks near the bot a few times a second, and a side thread looks for changes, works out which open space the bot has had in view, and builds a cutaway drawing from the game's own block models. The picture is rebuilt only when the bot enters another block or something near it changes; otherwise it is only moved.
- **Result:** 0.1 to 0.3 ms per frame (measured, one run on a machine without a graphics card), 0 rebuilds while the bot stands still, and no work while the screen is closed. One new picture took 5 to 13 ms on the side thread. A real graphics card's own time was not measured.
