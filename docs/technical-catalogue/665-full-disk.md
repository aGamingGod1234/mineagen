# #665 On a full disk the bot keeps listening and playing

- **Problem:** A full disk made the bot deaf: messages sent to it were thrown away, and it could not act because each action is written down first.
- **Solution:** It keeps what it cannot save in memory, plays on, and saves it all in the right order when the disk works again.
- **Result:** Player messages lost went from 105 to 1 in the same 300 disk failures (measured with invented failures, not in games).
