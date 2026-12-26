# #711 One bot whose saved order cannot be read no longer keeps every bot cut off

- **Problem:** One damaged or oddly saved order in one bot silenced every bot in the world, again after each reconnect.
- **Solution:** The AI side keeps what it can read of that bot, stops only that bot, and tells the player in chat.
- **Result:** In 11 of 11 staged cases the line stays up, before in 0 of 11 (measured with a pretend game).
