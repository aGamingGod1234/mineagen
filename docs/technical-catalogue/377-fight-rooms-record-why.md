# #377 The fight practice rooms record why the bot dies

- **Problem:** the bot kept dying in Nether fights, and the practice rooms said only "died", not what it was doing when the killing hits landed.
- **Solution:** each fight now keeps the server's own record of every hit (blocked or not, which reflex was in charge) and, five times a second, what that reflex said it was doing.
- **Result:** measured over 144 fights on main. The typical death is two 12-damage piglin hits on a bot with no armour, not one bad reflex step. A plausible shield fix was rejected in 48 fights instead of a full-game round (deaths 11/24 v 3/24, kills 16 v 42).
