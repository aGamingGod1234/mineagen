# #425 Lava searches turn toward lava they hear

- **Problem:** The bot heard the lava pool it needed for its portal, sometimes for many minutes, but kept tunnelling the wrong way because digging only reacted to what it could see.
- **Solution:** When a lava search tunnel stops, it now aims at the nearest lava it heard, tunnelling or digging stairs down to it, and drops a source it can't reach.
- **Result:** In five recorded spots, lava found 0 of 50 times before and 30 of 50 after (measured, 10 practice runs per spot and arm), with no extra deaths.

