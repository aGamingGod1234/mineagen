# At a lit portal the bot goes in instead of fetching armour (#787)

- **Problem:** The bot spent half an hour or more fetching armour at a portal it had already lit, and often never went in.
- **Solution:** A lit portal now means go in: put on what you carry, heal, step through. Behind a switch, off by default.
- **Result:** Measured in 13 pairs of one-hour games: in the Nether in 13 of 13 instead of 8 of 13, and sooner in every pair. Deaths per Nether minute stayed the same.
