# #372 Spectating the bot keeps working when it goes to the Nether or End and back

- **Problem:** The live "watch the bot" view piggybacks on the watcher's own game connection, and Minecraft only sends a player the world their body is in. So the moment the bot stepped through a portal, there was nothing left to show and the view shut off.
- **Solution:** The watcher's body now quietly follows the bot into each dimension. It waits invulnerable and flying above the world's top, so the server streams the bot's world again, and it is put back exactly where it was when the trip or the view ends.
- **Result:** Measured live on a real game client over one full trip: the view survived 6 of 6 dimension changes (Nether in and out, death and respawn, End in and out). On main it ended at the first portal. The watcher took 0 damage.
