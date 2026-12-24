# Searches that don't go round in circles (#770)

- **Problem:** looking for iron inside a patch of rock that never holds ore, the bot turned right after every tunnel and dug a square back to where it started, for up to 12 minutes.
- **Solution:** it turns once, then keeps going straight until the rock changes.
- **Result:** out of the patch in 60 of 60 simulated searches, before 5 of 60 (measured in a simulation).

- **Problem:** looking for a village in lake country, the bot walked the same few shores round and round, because one good walk made it forget every dead end.
- **Solution:** it remembers each walk the ground cut short by where it began, and does not start it again from there in the same search.
- **Result:** in 96 simulated worlds, repeated walks in one search went from 356 of 2,021 to 0 of 1,852 (measured in a simulation).
