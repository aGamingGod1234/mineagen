# #810 Keep the AI link up while an empty server pauses

- **Problem:** An empty Minecraft server goes to sleep to save power. To the AI side, a sleeping server and a frozen one looked the same, so it hung up on every sleeping server and kept redialling until somebody joined.
- **Solution:** Listen for the one small step Minecraft still runs while it sleeps. If those steps keep coming, the server is asleep. If they stop too, it is really frozen.
- **Result:** In 12 returns to a sleeping server, the bots used to be offline for 385 to 2,881 ms (median 1,086.5 ms); now the link was already up 12 of 12 times. At Minecraft's default settings the live test passes 3 of 3 cases, against 0 of 3 before. All measured on a real server.
