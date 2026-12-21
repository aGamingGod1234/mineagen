# #516 Iron with company: a practice room for zombies that turn up while the bot mines

- **Problem:** To test whether the AI should decide when a zombie interrupts mining, we needed a room where an ordinary player with no AI passes. The first room failed even with no zombie at all: the bot saw the iron along the wall only edge-on, never mined it, and dug down out of the room.
- **Solution:** Four iron ores the bot faces from the start, a scripted player that records its raw iron every half second, and a window set from real runs: the old version reached 3 raw iron at 48 to 65 s, so the card's window is 56 s, where it passes about half the time.
- **Result:** The scripted player passed 0 of 4 runs before and 6 of 6 after, at 16 to 20 s (measured). The old version with the real AI passed 4 of 8 runs at 56 s (measured).

- **Problem:** With the switch that lets the AI decide on zombie stops turned on, the mining job still gave up when a zombie came near. Nothing was waiting for an answer from the AI: the zombie slipped through four other checks.
- **Solution:** Each of those four checks now leaves a zombie to the AI too. The job no longer ends on its own hostile check between steps, or after a fight that timed out. A blocked ore is no longer written off, and a blocked mine no longer uses up one of the job's tries. Low health still ends the job, and with the switch off nothing changes.
- **Result:** Scripted runs that reached 3 raw iron with the switch on went from 2 of 4 to 4 of 4 (measured). The card then answered the real question: the AI deciding was no faster, at 12 of 29 against 12 of 28 within 56 s over 27 pairs (FAIL, measured), so the switch stays off.
