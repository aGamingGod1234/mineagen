# #647 Finish the walk or dig the bot started: eight ways to carry on, behind switches

- **Problem:** The bot stopped its walk or dig at the first obstacle (a lake, a zombie, a worn-out pickaxe, a cave under the tunnel) and handed everything back to the AI, also where a player would simply deal with it and go on. It finished about 6 in 10.
- **Solution:** Eight ways to carry on inside the same order, with one order of who goes first, so two of them never pull at the body at once.
- **Result:** 59.2% to 73.0% of orders finished (measured, 820 new places once each with both bots). Deaths 12 and 10.

- **Problem:** Next to a dry floor one step lower, the bot held jump, swam up past it into a closed pocket and drowned.
- **Solution:** It lets go of jump and climbs down onto the dry floor.
- **Result:** Drowned in 3 of 3 plays of that place before, 0 of 3 after (measured).
