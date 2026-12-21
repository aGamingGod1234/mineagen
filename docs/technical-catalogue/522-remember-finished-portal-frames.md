# #522 Remember a finished portal frame through a partial look

- **Problem:** The bot built a whole nether portal frame, glanced at it from an angle where three blocks were hidden, and decided the frame was unfinished. It spent its last 40 minutes fetching obsidian it didn't need.
- **Solution:** Memory now treats "I can't see it from here" as "unknown", not "gone". It remembers each frame block and lowers the count only when a block is seen missing.
- **Result:** Measured by replaying that game's 60 recorded frame sightings through the plan memory. After the frame was first seen whole, it read unfinished on 7 of 9 later looks before and 0 of 9 after. Across 24 recorded games the old memory misread 6 finished frames and cost 1 game its portal (counted from the recordings).
