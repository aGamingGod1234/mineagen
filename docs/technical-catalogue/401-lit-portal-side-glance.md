# #401 The bot keeps knowing its portal is lit after looking at it from the side

- **Problem:** a single look at its own lit portal from the side, behind or above made the bot's memory record it as unlit, because the eyes report "lit" only when they see inside the frame. The plan then sent the bot back to build another portal; in one game that cost about 80 minutes of wrong plan steps.
- **Solution:** the memory now tells "I could not see inside" apart from "I saw it is out", and only the second turns a remembered lit portal off.
- **Result:** in recorded 6 Dec games the bot treated its lit portal as unlit at up to 81% of the moments after lighting; after the fix, 0% in all 6 games (measured, replay through the memory code). In a practice room it forgot the portal 10 of 10 times before and 0 of 10 after (measured, Fisher p = 0.00001).
