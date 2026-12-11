# #430 Stronghold portal-room search heads for the lava it hears and tunnels to the frame

- **Problem:** the bot could hear the stronghold's portal room (its lava pool pops) but only searched passages it had seen, so with the room behind stone or below a drop it gave up 15 blocks away.
- **Solution:** the search now follows the lava sound like a player: stairs down until the pops sound level, a short tunnel through the wall plugging any lava, then on to the portal frame it sees.
- **Result:** measured in a stronghold practice room, 10 runs per arm: room reached 0 of 10 before, 10 of 10 after, with 0 deaths, 0 lava contact and 0 damage in both arms. Decoy lava pools are not yet tested.
