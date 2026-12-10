# #421 Eye search swims down to a lake below its bridge

- **Problem:** a bot out of blocks on its own bridge over a lake looked for water only 1-2 blocks below its feet, found air, and asked the same question about 650 times per room.
- **Solution:** look up to 8 blocks down for the water before giving up, and drop in to swim across.
- **Result:** stuck at the lake in 10 of 20 runs before, 1 of 20 after (measured, 40 live eye rooms, Fisher p = 0.003); deaths 0 v 0, water rooms 6/6 v 6/6.
