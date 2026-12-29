# #670 Minecraft 26.4 as a fourth version

- **Problem:** a new Minecraft version renames and moves things, and some of them still compile. In 26.4 running water has the same name as a water source, so a bot that reads names takes a stream for a place to fill its bucket.
- **Solution:** one small layer for each game version answers such questions the same way everywhere, and the same checks run on all four versions.
- **Result:** water and lava are told apart on 4 of 4 versions (measured, by the Java checks). On 26.4.1 the bot finished its scripted orders in 3 of 3 runs (measured, no AI model).

- **Problem:** 26.4 stores the world's blocks for the graphics card in a new way. Each face is a short note that points to a shape shared with other faces. The control center's 3D window moves and sorts faces one by one, so shared shapes would land in the wrong place.
- **Solution:** in our copy every face gets a shape of its own, so moving, joining and sorting work as before and the game's own drawing still reads it.
- **Result:** the window is drawn by the game's own renderer on 26.4.1, by day and by night (measured: one real game on a machine without a graphics card, pictures looked at).
