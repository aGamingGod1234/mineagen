# #651 A damaged save file no longer stops the bot for good

- **Problem:** One damaged save file could leave the bot unable to think, act or look around at every later start, for good.
- **Solution:** Every store now sets an unusable file aside, keeps each piece that can still prove itself, and says what was lost.
- **Result:** Out of the same 1,000 damaged files, bots stuck for good went from 564 to 0 (measured with invented damage, not in games).
