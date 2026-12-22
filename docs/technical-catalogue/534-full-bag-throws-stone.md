# Full bag: throw spare stone so digging, trips, mining and pickups go on (#534)

- **Problem:** The bot carried 33 stacks of plain stone and refused to dig on, because the next stone had nowhere to go. Throwing a stack away first didn't help: it flew back into the bag two seconds later.
- **Solution:** Leave worthless stone where it falls. For something worth having, throw one stack while walking to the good drop, so the drop gets the free slot, and always keep 16 stone for the next pickaxe or furnace.
- **Result:** Five full-bag practice rooms went from 0 of 15 finished to 15 of 15, and nothing it still needed was thrown (measured, no AI). Full bags ended about 8 orders a game in 24 recorded games (counted from logs). Full games with it on are not tested yet.
