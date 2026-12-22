# #524 Frame memory: drop the frame-vs-frame rules

- **Problem:** The bot remembers portal frames block by block, but the frame finder sometimes reads a frame one block off when part of it is out of view. Each rule that let one frame rule another out fixed one case and broke another: real frames were refused, or stale ones listed.
- **Solution:** Drop those rules. Each frame keeps only its own blocks, and while a lit portal is remembered nearby the bot is not told to finish any other frame.
- **Result:** Measured on 22,783 simulated looks. Misread frames heading the obsidian line next to a lit portal: 78 → 0. Finished frames read as short: 31 → 0. The removed rules were about 25 lines; the new rule is 2.
