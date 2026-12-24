# #600 Always save the world when the server stops, even if the AI has disconnected

- **Problem:** If the AI disconnected at the moment the server was stopping, the world was not saved and the server never closed.
- **Solution:** A goodbye message that cannot be delivered no longer interrupts the shutdown. The mod always cleans up, then lets Minecraft save.
- **Result:** With the disconnect forced, the world was saved 0 of 2 times before and 2 of 2 after. With the message queue forced full, 0 of 1 before and 1 of 1 after. Measured on real servers.
