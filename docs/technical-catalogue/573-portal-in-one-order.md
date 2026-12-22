# The portal order goes on where it used to say "no site" (#573)

- **Problem:** The bot stood next to the lava with everything it needed and still said it could not build the portal. Its building rules want a flat, open site, and real caves have none. In 24 recorded games it gave up this way at 8 pools in 7 games.
- **Solution:** When the tidy way fails, the same order casts the frame in place out of the rock, digs or steps its way to each block, and lights it.
- **Result:** At four real pools where it used to give up, the portal was lit in 11 of 16 plays, against 0 of 16 before, and nobody was hurt (measured in places rebuilt from recorded games, no AI). Four of the five misses were at the fourth pool, a ledge over a lava lake. Full games with it on are not counted yet.
