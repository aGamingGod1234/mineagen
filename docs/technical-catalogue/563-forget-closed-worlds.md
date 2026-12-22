# #563 Forget a world when it closes

- **Problem:** Every world you closed stayed in memory, so a game that opened ten worlds was still carrying all ten.
- **Solution:** One place now forgets everything the mod knows about a world the moment it closes, and takes its bots off a list of connections they could never leave by themselves.
- **Result:** After ten small worlds, the practice server went from 562 MB to 169 MB and single player from 450 MB to 258 MB (measured on the same machine, one run each).
