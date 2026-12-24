# #726 A search's walk builds on where it would stop

- **Problem:** Looking for something, the bot walks far and may not dig or place on the way. Shut in by rock, trees or a ledge, it gave the walk up: 1,032 of 3,486 such walks (measured over recorded orders).
- **Solution:** Only at the moment it would give up may the walk dig, bridge or pillar on, once and with a limit of blocks: 48 to a named spot, 16 straight along a heading.
- **Result:** On 96 random places where such walks came up, 236 of 384 orders finished instead of 209, and it died once instead of 5 times (measured, one play a side, same places). In 24 whole searches it found the thing 10 times with and without, and walks that ended "no way" fell from 53 to 16 (measured).
