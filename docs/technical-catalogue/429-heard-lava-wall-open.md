# #429 Stronghold digs open the portal room wall past heard lava and plug it

- **Problem:** the bot could hear the portal room's lava through the wall, but its safety rule refused to break any block near lava it heard, so it stopped one block from the room.
- **Solution:** for lava heard level with a sideways tunnel, the bot now opens the wall with a block in hand and plugs the lava that appears, as a player does. Lava above or below, and lava lakes, still stop it.
- **Result:** measured in a stronghold practice room, 10 runs per arm. The bot reached the room 0 of 10 times before and 10 of 10 after, with 0 deaths and 0 lava contact in both arms.
