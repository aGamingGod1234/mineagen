# #358 Stop the tunnel digger throwing cobble to make room for cobble, and use up worn pickaxes first

- **Problem:** Digging a tunnel with a full bag, the bot threw a whole stack of cobblestone to make room for the next cobblestone, then walked over the stack, picked it up and threw it again, about 41 items thrown for every block it mined.
- **Solution:** It now leaves the extra cobble on the floor, only throws other junk while it still keeps 16 building blocks, and logs every item it throws by reason.
- **Result:** Cobble thrown in an 80-block full-bag tunnel fell from 31,900 to 0 over 10 rooms (measured, 10 practice rooms per side).

- **Problem:** The bot kept pickaxes with one or two uses left for the whole game, because three separate "too worn" cutoffs made it skip them and wear down its good pickaxe instead.
- **Solution:** One wear rule: a worn pickaxe is used first while tunnelling until it breaks, then the next one.
- **Result:** Rooms ending with a near-dead pickaxe still carried fell from 10 of 10 to 0 of 10 (measured, 10 practice rooms per side).
