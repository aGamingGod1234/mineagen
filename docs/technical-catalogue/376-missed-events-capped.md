# #376 Missed events no longer bloat a wake

- **Problem:** While the bot is busy, the dangers and failures it misses pile up and are all handed over on its next wake. A long fight could make one wake 155 KB, mostly repeated copies of the screen around the bot.
- **Solution:** Past 16 KB, the oldest missed events shrink to their core facts, everyday events first and dangers last. Threat rows, hits and failures always stay.
- **Result:** Wakes over 16 KB went from 49 to 15, the largest from 155 KB to 92 KB, 0 threat rows were dropped and 607 KB were removed (measured by replaying 334 real wakes from 83 games offline).
