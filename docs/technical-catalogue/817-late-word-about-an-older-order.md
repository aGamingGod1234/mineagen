# #817 A late word about an older order no longer cuts off every bot

- **Problem:** All bots share one connection to their AI. When one bot's order ended while a question about it was still travelling, the late answer looked like a fault, and every bot was cut off.
- **Solution:** Messages that can honestly be late are now dropped and noted. Everything that cannot be late is still treated as a fault.
- **Result:** Over the small and random orders on a real server with a stand-in AI, the connection was cut 52 times in 412 orders before and 0 times in 508 orders after (measured).
