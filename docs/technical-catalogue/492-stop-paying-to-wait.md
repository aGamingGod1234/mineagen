# #492 Add a switch to stop paying the model to wait while a step runs

- **Problem:** The bot's AI paid for a model call every ~10 seconds just to keep waiting while a long step ran, and sometimes gave up waiting and lost the step's result. Nothing in our own logs showed these calls.
- **Solution:** We traced the extra calls to Codex's script tool handing back after 30 seconds, and added a switch that launches Codex with a yield longer than any step, so a step's result comes back in one reply.
- **Result:** Modelled from 10 recorded full games: up to 14% fewer model calls (up to 0.52 of 3.66 per game-minute), and at most 6 step results cut short (only when a steer arrives mid-step) instead of about 223 lost to early turn ends. Those lost results sit behind at most about 1 in 5 of the orders the bot never came back to. Not yet measured in games; the switch is off until paired games run.
