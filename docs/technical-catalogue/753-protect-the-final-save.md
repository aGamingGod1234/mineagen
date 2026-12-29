# Protecting the last world save (#753)

- **Problem** Minecraft saves the world after the server’s stopping event. If one cleanup step threw an exception, the remaining listeners and the final save could be skipped.
- **Solution** Each Mineagen stop listener catches failures and lets the next one run. Shutdown still writes every queued route and waits for the files before clearing the bots’ memories.
- **Result** In a staged Minecraft 26.3 shutdown, a test placed an emerald block and queued three routes just before throwing. The earlier server hung and was terminated after 42 seconds. The block was present after reopening in 0 of 1 worlds before and 1 of 1 after. Complete route files went from 0 of 3 to 3 of 3. The revised server also handled a second failing listener in the same shutdown.
