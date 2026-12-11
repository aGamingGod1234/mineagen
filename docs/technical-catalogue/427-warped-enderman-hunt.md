# #427 Warped-forest enderman hunt: stare from the shelter and hop to new ground

- **Problem:** the bot's pearl hunt sat in one shelter. When it moved, it built half its shelter on a narrow bridge or tunnel end and walled itself in, so its next hop could not leave the cell.
- **Solution:** the hunt hops to known ground toward the last enderman seen or heard. It builds a shelter only on a spot where every block fits on firm, seen ground, and otherwise moves first.
- **Result:** in one 150-game batch, hops stuck in place fell from 323 to 17 and the share of hops that arrived went from 21% to 43% (measured, from the hunt's own receipts). Over 250 warped practice games per arm, passes went from 27 to 111 and pearls held from 18 to 127, with deaths flat (11 v 10) (measured).
