# #536 Practice rooms stop once their answer is clear

- **Problem:** Every comparison of two versions of the bot replayed each practice room ten times, although most rooms end the same way every time.
- **Solution:** The batch stops a room after three identical results on both sides or seven clean opposite ones, and keeps playing the rooms that go both ways or where the side that passes more also dies more.
- **Result:** About half the plays (2,566 to 1,340) and 36% less machine time for the same answers (measured by replaying 324 past rooms, one copy at a time; not yet timed on a new batch). The worst-case chance of a false alarm stays at 1.3% (calculated exactly).
