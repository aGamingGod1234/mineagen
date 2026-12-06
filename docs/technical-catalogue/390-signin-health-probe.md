# #390 Batch checks each sign-in's speed before games start and stops games whose model turns time out

- **Problem:** One of the bot's two model accounts started answering every request about 5 s late and failing about a third of them. Its games kept playing for 3 hours with up to half their thinking turns timed out, and our "did the game start properly?" check never fired, because the bot's skills kept finishing actions on autopilot.
- **Solution:** The batch now times a few tiny requests on each account before it hands out games, and moves games off a slow account. On the game machine, a game whose model turns mostly time out in its first 12 minutes is stopped and replayed on the other account.
- **Result:** Replayed over the 24 real games of the 6 Dec batch, the new start check stops 9 of the 12 games on the slow account and 0 of the 12 on the healthy one, where the old check stopped 0 of 24 (measured offline from those games' turn logs). That is about 25 of 36 wasted game-hours saved (estimated). The probe separates the accounts at about 5.8 s v 1.2 s first-token time (measured live on 7 Dec).

