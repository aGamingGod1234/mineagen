# #384 Runs from a mob stop with 4 blocks of floor before a lava edge

- **Problem:** On a narrow Nether walkway the bot backed away from mobs until it reached the very end, and the next hit knocked it into lava. It could not tell it was nearing the end, because it never saw the lava far below.
- **Solution:** When running from a mob, it now treats air with no visible floor beneath as a cliff, and stops with four blocks of floor still behind it.
- **Result:** Lava falls went from 30 to 4 in 192 fights, and deaths from 54 to 31. Measured in paired practice-room batches with a Fisher test.
