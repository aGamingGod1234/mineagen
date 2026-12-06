# #374 The bot keeps its survival reflexes through a long coordinator outage, and the roster tile shows a confirmation wait

- **Problem:** if the program running the model crashed or lost its connection, the bot kept its survival reflexes, but only for an hour. After that it stood in fire and let creepers walk up and explode.
- **Solution:** reflexes kept through an outage now hold until a coordinator comes back, and their hour restarts when it does.
- **Result:** after an hour with no coordinator, fire put out in 6 of 6 runs against 0 of 6, creeper damage 0 to 0.5 health against 10.4 to 14.1, and lava escaped 3 of 3 against 0 of 3 (measured, live server with the game clock run forward past an hour, 3 runs per jar).
