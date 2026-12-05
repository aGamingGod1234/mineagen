# #365 The bot walks its own trail back up after a respawn off it or past a caved-in stretch

- **Problem:** After respawning at a bed beside its old tunnel, the bot knew the way it had walked down but could not start on it from the bed, so every "walk my trail back up" request was refused.
- **Solution:** The bot now takes a short path-found step from where it stands onto the nearest footstep it remembers, and goes round by the other side of a loop when one stretch is blocked.
- **Result:** Got back to the surface in 10 of 10 bed-respawn runs, against 0 of 10 before (30 refusals before, 0 after), in 14 s (measured, 10 room runs each). With one stretch of a remembered loop filled with gravel, it went round the other way and surfaced in 10 of 10 runs, against 0 of 10 (median 32 s, measured the same way).
