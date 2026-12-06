# #389 Missed events list each mob once; route memory saves off the tick

- **Problem:** In a long fight, every missed event the bot was handed repeated the full description of every mob around it, so one wake could carry 25-139 KB of the same blazes.
- **Solution:** Each mob is described once, where it was first seen, with how often it was seen since, its latest distance and the hits it landed.
- **Result:** Of 284 oversized missed-event lists replayed from 326 real games, 48 stayed over 16 KB before and 26 after. Mob rows are now the largest part of none of them, and no mob is dropped (74 before). Measured offline.

- **Problem:** Every autosave built each bot's whole remembered route (up to 32,768 footsteps) as a tree of objects on the server's tick thread and then wrote it to disk there.
- **Solution:** The route is written straight out as text, byte for byte the same file, and the disk write moved to a background thread.
- **Result:** Per bot per save, 12.2 ms and 24 MB of garbage became 4.4 ms and 5.5 MB, and 1.6-9 ms of disk time left the tick. Measured on one test machine, full-cap route, 60 saves.
