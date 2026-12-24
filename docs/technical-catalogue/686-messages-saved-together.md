# #686 Waiting messages are saved together

- **Problem:** A crowd talking to several bots at once silenced them all. Every message took four saves, and the note for the bot's model was thrown away and begun again with each new message.
- **Solution:** Waiting messages share one save, the note is begun again at most once, and any message that cannot be taken is counted and told in the game.
- **Result:** With 8 bots and 4 messages a second each, half of the messages are heard within 1.2 to 2.2 s in place of 16 to 20 s. Lost messages went from 94 of 1,792, none told, to 31 of 1,792, every one told in the game (measured on four Windows machines with a pretend game).
