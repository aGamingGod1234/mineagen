# #801: Read a message to the bot before the chat it overheard

- **Problem:** A bot that stood idle while people chatted kept every line it overheard and read them oldest first, 32 per AI turn. Someone who spoke to it after 1,000 lines was heard in turn 32.
- **Solution:** A message to the bot jumps the queue together with the lines just before it. The older lines stay unread and are caught up on later, so nothing is forgotten. The mailbox also remembers which lines it has looked at, and no longer searches the whole pile every turn.
- **Result:** Measured with the real coordinator and a stand-in AI, 3 runs a side. Behind 1,000 overheard lines: heard in turn 32 before, in turn 1 after; our own time 10,095 ms before, 16 ms after. Behind 320 lines: turn 11 before, turn 1 after. With no chat waiting: turn 1 both times. 654 simulated power cuts lost nothing.
