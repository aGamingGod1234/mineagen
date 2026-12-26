# #815 Mark checked messages on the objects themselves, not in one huge set

- **Problem:** The AI side remembered every checked piece of every message in one set. With 16 bots the set grew by thousands of pieces a second, and each time it had to double, all bots froze while it was moved, for up to 285 ms.
- **Solution:** Put the mark on the piece itself, as a private field that only the checker can set and that no copy or wrapper can carry. There is no set left to move and nothing to clean up.
- **Result (measured on recorded messages):** the longest stop over 12,000 messages fell from 285, 239 and 197 ms to 23, 23 and 24 ms, three runs a side. Memory in use with 16 bots fell from about 48 MB to 19 MB. In whole 16-bot games, six a side, memory in use fell from 120 to 100 MB in the middle game. Stops over 100 ms went from 91 to 48 in all, which is a hint and not proof, and stops over 200 ms stayed about the same (21 and 18).
