# Full bag: throw spare stone so digging, trips, mining and pickups go on (#534)

- **Problem:** The bot carried 33 stacks of plain stone and refused to dig on, because the next stone had nowhere to go. Throwing a stack away first didn't help: it flew back into the bag two seconds later.
- **Solution:** Leave worthless stone where it falls. For something worth having, walk to it first and throw one stack there, so the good drop gets the free slot. Always keep a stack of stone, plus the stone the order is collecting.
- **Result:** Nine full-bag practice rooms went from 0 of 27 finished to 27 of 27, and nothing it still needed was thrown in them. Another, getting 8 stones with a full bag, went from about 130 seconds and a broken pickaxe to 13 seconds (measured, no AI). Full bags ended 180 orders in 24 recorded games, about 7 a game (counted from logs). Full games with it on are not tested yet.
