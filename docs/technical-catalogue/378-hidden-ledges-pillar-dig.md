# #378 The bot steps down to hidden ledges and digs down its pillar instead of through open sky

- **Problem:** The bot stood on a deck and could see open air past the edge, but not the floor of the ledge below, which was hidden under the lip. Its path planner treated "air with nothing seen under it" as a dead end, so it never walked to the edge to look down.
- **Solution:** A drop whose bottom the bot has not seen now counts as unexplored ground, the way a player walks to a ledge to look over it.
- **Result:** Step-down room 0/16 before, 16/16 after (measured in practice rooms).

- **Problem:** On the End pillar, the bot built a bridge off the top and then tried to dig down through open sky. The dig was refused, and the model's own fix was to pour water and jump, a 50-block fall.
- **Solution:** The dig walks back along its own bridge to the pillar it climbed and digs down that instead.
- **Result:** 0 of 12 safe descents before, 12 of 12 after, with 0 damage (measured, 2 rooms of 6 digs each side).
