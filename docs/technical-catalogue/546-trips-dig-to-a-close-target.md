# PR 546: trips dig straight down to a close target, and take the right pickaxe to an ore

- **Problem:** Told to go to a spot four blocks under its feet, the bot walked 200 blocks in circles above it and gave up. "Close enough" ended at 3 blocks and "dig down" began after 4, and it stood in the gap.
- **Solution:** Let digging begin exactly where "close enough" ends.
- **Result:** The practice room went from 0 of 4 in 60 s to 4 of 4 in 2 s (measured, no AI).
