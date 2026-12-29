# Stop walking back and forth in the search for the portal room (#730)

- **Problem:** Searching a stronghold for the End portal, the bot sometimes paced between two spots four blocks apart until its time ran out.
- **Solution:** It remembers every place it really stood, not only those far from older ones, so a walk that ends a step short still counts as having been there.
- **Result:** Measured in a simulator with walks that end a block short: portal room found in 141 of the same 200 made-up strongholds before, 200 of 200 after, with 23,902 walks before and 3,654 after. In the one played stronghold where it happened, it had cost 288 walks and 1,106 of 1,200 seconds (measured, before the change).
