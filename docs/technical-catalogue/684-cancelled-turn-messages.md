# #684 A cancelled turn's messages are offered again

- **Problem:** Two turns share one mailbox. The second skips what the first one holds. If the first is cancelled in that instant, it hands its messages back, and the second then moved the bookmark past them, so the bot never read them.
- **Solution:** Whoever is still reading is told about the messages handed back, so the bookmark never moves past them.
- **Result:** Messages never read went from 356 of 2,904 to 0 of 2,904 in the same 24 random runs (measured with invented chat and cancelled turns, not in games).
