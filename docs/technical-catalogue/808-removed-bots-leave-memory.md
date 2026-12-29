# #808 Let a removed bot go from memory

- **Problem:** Every bot that was ever removed stayed in memory until the server stopped. The Minecraft server kept its whole body, with its inventory and advancements, and the AI side kept the last thing it saw. A server where many bots come and go fills up slowly.
- **Solution:** The memory of where a bot walked no longer holds on to its body, only recognises it while it exists. The AI side throws away a bot's last look when it is removed, also when the connection between the two was down at that moment. Saved plans and walked routes stay on disk.
- **Result:** Per removed bot, the server gained 0.634 to 0.640 MB before and at most 0.008 MB after; the AI side 0.326 to 0.407 MB before and 0.017 to 0.020 MB after. Measured after forced clean-up over 600 bots made and removed, 3 runs each way. After 704 bots the server held 704 old bodies before and none after.
