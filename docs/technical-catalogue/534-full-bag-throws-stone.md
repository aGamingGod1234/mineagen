# Full bag: throw spare stone so digging, trips, mining and pickups go on (#534)

- **Problem:** The bot carried 33 stacks of plain stone and refused to dig on, because the next stone had nowhere to go. Throwing a stack away first didn't help: it flew back into the bag two seconds later.
- **Solution:** Leave worthless stone where it falls. For something worth having, throw a stack in the same moment the good drop appears, so the good drop gets the free slot.
- **Result:** Three full-bag practice rooms went from 0 of 9 finished to 9 of 9 (measured, no AI). Full bags ended about 8 orders a game in 24 recorded games (counted from logs). Full games with it on are not tested yet.
