# #813 Look less often at bots with nothing to do

- **Problem:** An idle bot studied the whole world around it twice a second even when nothing was happening, and 16 of them kept both the server and the AI side busy. Simply looking less often would have made them slow to notice trouble.
- **Solution:** A bot rests its eyes only while it is safe and nothing around it changes. A cheap check every tick wakes it the moment something does.
- **Result:** With 16 idle bots, looks fell from 20 to 8 a second, the AI side's processor use from 122 to 47.7 ms per second, and the server thread's from 232.5 to 165.71 (medians of three runs a side). With one bot, looks fell from 2 to 0.5 a second, too small to feel. In 15 kinds of surprise, a resting bot was looked at as fast as before or within the old half second. All measured on a real server with a stand-in AI.
