# #814 Tell a returning AI about the danger it missed without stopping every bot

- **Problem:** While a bot's AI is down, every danger it meets is kept for later. When 16 bots came back together with 300 dangers each, a full message was built for all 4,800 at once and everything stood still for 6 to 8 seconds.
- **Solution:** Work out what a danger will say when it happens, once, and only put the pieces together at the end. The hard part was keeping every letter the same, because the length of the bot's task decides which version of a danger is told, and the task can change in between. So both versions are kept.
- **Result (measured on recorded dangers):** three runs a side, 16 bots with 300 dangers each: the stop fell from 6,466, 8,030 and 6,412 ms to 596, 639 and 454 ms. Each danger costs about 1 ms more when it happens. The AI reads the same text, byte for byte, in 3,200 of 3,200 comparisons.
