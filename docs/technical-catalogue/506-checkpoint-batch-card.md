# #506 Play a checkpoint batch under a test card and stop at its verdict

- **Problem:** A save-point A/B played every game it planned, at about 486 model calls a game, even when the first dozen pairs already showed the change did nothing.
- **Solution:** The batch plays under a test card. It judges after every pass, in a fixed order that early finishers cannot bend, and starts no new game once the verdict is in.
- **Result:** Estimated from replays of recorded rounds, not a live run: on the 22 Nov round, 36 of 156 games (about 58k model calls) would not have been played. On two other no-gain A/Bs, 33% and 85% of the games would not have been played.

