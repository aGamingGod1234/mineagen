# #391 A watcher left above the Nether or End by a server crash comes home on login, and a parked watcher earns no advancements

- **Problem:** The watcher's body waits above the Nether or End while it follows the bot. If the server crashed then, the watcher logged back in at that spot with flight off and fell to death. The watcher also collected the bot's Nether and End advancements without playing.
- **Solution:** The watcher's home spot is saved with the world, written in the same save pass as the player file. The next login takes the body home before it can fall. While the body is parked, its advancement awards are refused.
- **Result:** Measured live on a real game client, two runs per arm. Rejoin after a crash: home and alive 2 of 2 on this branch, dead from the fall 2 of 2 on main. Advancements earned by following: 0 of 2 on this branch, 2 of 2 on main.
