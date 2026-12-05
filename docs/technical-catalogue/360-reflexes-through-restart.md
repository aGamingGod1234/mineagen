# #360 Bots keep their survival reflexes when the coordinator restarts

- **Problem:** when the AI's coordinator crashed or restarted, every bot lost its survival reflexes at once, so a bot in lava just burned.
- **Solution:** a disconnect now keeps only the built-in survival rules, drops the AI's own rules and tells the next coordinator to resend.
- **Result:** a bot dropped into lava with no coordinator escaped 3 of 3 times instead of dying 3 of 3 times. Measured live on a test server through the production coordinator.
