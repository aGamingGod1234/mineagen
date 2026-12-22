# #532 Practice rooms play at three times the speed by default where that is the same game

- **Problem:** Practice rooms that could safely run three times faster were running at normal speed, because someone had to remember to ask.
- **Solution:** The batch runner knows which rooms were shown to play the same game fast, and speeds those up by itself. A speed written on a room still wins.
- **Result:** 42% of recent room time was in rooms that could have run fast (measured over 523 batches). A room takes about half the time at the faster speed (measured, 959 paired rooms of all 43 scripts checked: 2,154 to 1,103 machine-minutes). Together about 20% less machine time (estimated, not yet measured on new batches).
