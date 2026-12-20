# #492 Stop paying the model to wait while a step runs

- **Problem:** The bot's AI paid for a model call every ~10 seconds just to keep waiting while a long step ran, and sometimes gave up waiting and lost the step's result. Nothing in our own logs showed these calls.
- **Solution:** We traced the extra calls to Codex's script tool yielding after 30 seconds, and raised that yield to 30 minutes so a step's result comes back in one reply.
- **Result:** 14% fewer model calls, 3.66 → about 3.14 per game-minute. The before figure is measured over 10 full games; the after figure is estimated by removing the measured hidden calls. The model now loses 0 step results to early turn ends, against 19 in one recorded game.
