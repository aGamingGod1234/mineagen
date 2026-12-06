# #369 A game moves to a second sign-in when its model account runs dry or logs out

- **Problem:** a long game ran on one model account. When that account ran out of usage or logged out, the bot froze until the limit reset, often for hours, even with a second account on the same machine.
- **Solution:** the coordinator now keeps a list of sign-ins, marks a dry one blocked until its reset, and restarts the same goal on the next free one, once per failure, falling back to the earliest reset when all are dry.
- **Result:** time from a dry account to the bot thinking again went from the account's reset time (hours in past overnight games) to about 1 second (measured in the coordinator test with a fake provider).
