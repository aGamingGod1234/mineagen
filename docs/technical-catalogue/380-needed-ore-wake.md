# #380 Needed ore in view now wakes the bot mid-walk, and it mines it on the way

- **Problem:** the bot walked past iron it needed, because sightings during a long walk were folded away and a blocking walk could not be woken at all.
- **Solution:** a one-per-vein ore notice that names the detour, its cost and the step to resume, sent as a wake or as an early return from a blocking walk; the model decides.
- **Result:** iron mined on the way 0/10 to 10/10 games (measured, practice-room A/B, p = 5.4e-6); about 15 s added to the walk (measured median); 0 detours when no iron was needed (measured, 5 games each).
