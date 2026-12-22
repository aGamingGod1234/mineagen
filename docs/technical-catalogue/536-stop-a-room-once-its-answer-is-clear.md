# #536 Practice rooms stop once their answer is clear

- **Problem:** Every comparison of two versions of the bot replayed each practice room ten times, although most rooms end the same way every time.
- **Solution:** The batch stops a room after three identical results on both sides or five clean opposite ones, and keeps playing only the rooms that go both ways.
- **Result:** Half the plays (1,855 to 930) and 38% less machine time for the same answers (measured by replaying 234 past rooms; not yet timed on a new batch). The worst-case chance of a false alarm goes from 1.3% to 1.4% (calculated exactly).
