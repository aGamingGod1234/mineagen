# #809 A bot out at sea stops searching the same water for a shore every tick

- **Problem:** A bot far out at sea searched the same 3,000 blocks of water for a dry spot 20 times a second, because it only remembered a shore it had found and never that there was none.
- **Solution:** It now remembers "no shore here" and keeps looking only at the few blocks whose answer could still change. The moment it moves, a block changes or it sees something new, it searches again, so it is never late.
- **Result:** Our work per game step at sea went from 1.18 to 0.68 ms for one bot, and from 8.89 to 6.20 ms for four (measured, middle of 3 runs a side at real game speed). It swam the same distance in every run.
