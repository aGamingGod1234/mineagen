# #600 Save the world on stop even if the AI has disconnected or its queue is full

- **Problem:** If the AI disconnected at the moment the server was stopping, the world was not saved and the server never closed.
- **Solution:** A goodbye message that cannot be delivered no longer interrupts the shutdown. The mod closes its side, then lets Minecraft save.
- **Result:** With the disconnect forced, the world was saved 0 of 2 times before and 2 of 2 after. With the message queue forced full, 0 of 1 before and 1 of 1 after. Measured on real servers, before this was moved onto the current main.
