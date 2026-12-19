# #442 Air reflex: a last-breath rise the AI cannot switch off (off by default)

- **Problem:** the AI could switch the air reflex off to dig, and then nothing raised the bot: it drowned 10 times of 10 in the room rebuilt from that game.
- **Solution:** the switch-off quiets only the early rise; a rise at the last bubble stays and the AI cannot remove it.
- **Result:** drowned 10 of 10 before, 0 of 10 after in that room (measured, 10 runs a side). Cost in an underwater fight: median damage 2 before, 6 after (measured, 10 a side), which is why it ships off by default.
