# #353 Tell the agent its blaze rods are not safe until it is clear of the spawner

## A "done" that was not done

- **Problem:** When the bot reached seven blaze rods, the fight told the AI "done", even while the bot was still sealed in its cover cell three blocks from a working blaze spawner. The AI moved on as if the rods were safe, and the trip home through the portal was never planned. Six different exits of the spawner fight (the sealed cell, a retreat that ran out of time, a retreat that found no way out, a count reached outside the hold, a doorway that would not reopen, and the open-fight walk-away) all said the same "done".
- **Solution:** At the rod count, "done" now needs the bot to be 16 or more blocks from the spawner. Closer than that it says "rods held, not safe", with the distance to the spawner, how many blazes are near and in sight, and the remembered portal plus the one call that walks the remembered route back to it.
- **Result:** In model-free practice rooms (measured, 10 fortress starts per version), the old code said "done" from inside the cell 1 of 1 times it reached seven rods; the new code said "not safe, 3 blocks from the spawner" 3 of 3 times. Effect on rods brought home in games with the AI: not yet measured.
