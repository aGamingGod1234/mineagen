# #614 A look no longer waits for ground still being made

- **Problem:** Just after a bot arrived somewhere new, one look around could stop the whole server for seconds. Minecraft says "that ground is there" as soon as someone wants it, while it is still making it. The bot believed that and read a block there, and Minecraft then held the server until the ground was finished.
- **Solution:** Ground still being made counts as not there yet, for looking and for the quick reactions to lava, edges, arrows and mobs. The bot sees it a moment later, once it is ready.
- **Result:** Measured, 48 arrivals a run with 4 bots on the same machine. Looks that held the server for more than 50 ms: 57, 34 and 50 before; 3, 3 and 6 with the first version, which still waited in the edge check; 1 and 4 with the final one, none of them waiting for ground. The longest look fell from 6.1 s to 0.09 s.
