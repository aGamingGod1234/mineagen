# #811 Healthy bots start at once when another AI program is slow

- **Problem:** Bots can run on two different AI programs. When a world opened, every bot waited until both programs had answered, so one program that started slowly or hung froze the other one's bots too.
- **Solution:** Each program's bots now start as soon as their own program has answered, while the full check goes on behind them. Dropping the connection in the middle of that wait no longer kills the helper that runs the AIs.
- **Result:** With Codex 10 s late, the Claude bot could play after 0.01 to 0.02 s instead of 10.11 to 10.30 s; with Codex hanging, after 0.01 to 0.02 s instead of 15.1 s (measured, 3 to 4 runs a side on a real server with stand-in AI programs). When both start normally, the difference is a fraction of a second.

- **Problem:** When an AI program crashed the moment it started, the bot often gave up its order for good, even if the program worked again a second later. A crash can be noticed in two ways, and only one of them was treated as "try again".
- **Solution:** Both signs of the crash now count as the same thing: the bot keeps its order, tells the player it is still trying, and plays on when the program is back.
- **Result:** The bot lost its order in 99 of 120 crashing starts before and 0 of 120 after (measured, helper only). On a real server with the harmful order of events forced, 9 of 12 before and 0 of 12 after (measured, stand-in AI programs).
