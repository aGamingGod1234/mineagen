# #411 Portal-room search walks the stronghold's floors and climbs out of holes

- **Problem:** At the stronghold the bot never found the portal room. Its search kept walking to the tops of walls, stopped whenever it saw ore, and once it fell into a cave under a broken stretch of corridor floor, three blocks below and right next to the room, it could not climb back out and paced the cave until time ran out.
- **Solution:** The search now walks the stronghold the way a player does: real floor only, least-visited halls first, doors last, past ore. A walk that may not build may now put down one or two blocks to climb onto a ledge it can see, and such a climb never digs.
- **Result:** Portal room found from the near start 9 of 10 times with the change against 0 of 6 on main (measured, model-free practice rooms, 20 game minutes each). Every pass climbed out of the cave by pillaring; versions without the ledge climb got 6 of 10 and 4 of 10.
