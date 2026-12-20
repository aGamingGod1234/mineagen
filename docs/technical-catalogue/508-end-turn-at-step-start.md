# #508 Skip the model call that only ends the turn after a step starts


- **Problem:** Each time the bot started a long step, its AI paid for one more model call whose only job was to say "I'm done for now". That was about 1 in 6 of all its calls.
- **Solution:** The coordinator ends the turn itself once it has handed the AI a "step started" result. First it checked, on recorded moments, that the AI doesn't get confused when it later sees the step marked as interrupted.
- **Result:** Modelled from 10 recorded full games: up to 17% fewer model calls (0.62 of 3.66 per game-minute). Decision test, measured: 0 of 20 moments re-issued the running step either way, and the AI made the same kind of first move in 18 of 20. Not yet measured in full games; the switch is off until paired games run.
