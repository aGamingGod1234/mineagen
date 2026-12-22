# #542 Remember a lava pool and look at it again

- **Problem:** The bot saw a lava pool, did something else for a minute, and then told itself there was no lava. What it sees fades from its working memory after 10 seconds, and each kind of order kept its own notes.
- **Solution:** Every order that takes lava now shares one memory of the pools it has seen. A remembered pool only says where to look: the bot turns, walks closer and opens the rock in the way, and goes on only once it sees lava there again.
- **Result:** With the pool hidden behind rock, the bot got its frame or portal in 5 of 8 practice rooms, against 0 of 8 before (measured, no AI calls; the card's paired test passed). It cast the full frame in 4 of 4 and lit the portal in 1 of 4. No damage in either. In 24 recorded full games the old behaviour may have cost the portal in 1, so the gain in a real game is small (estimated from recordings).
