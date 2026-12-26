# #811 Healthy bots start at once when another AI program is slow

- **Problem:** Bots can run on two different AI programs. When a world opened, every bot waited until both programs had answered, so one program that started slowly or hung froze the other one's bots too.
- **Solution:** Each program's bots now start as soon as their own program has answered, while the full check goes on behind them. Dropping the connection in the middle of that wait no longer kills the helper that runs the AIs.
- **Result:** With Codex 10 s late, the Claude bot could play after 0.01 to 0.02 s instead of 10.11 to 10.30 s; with Codex hanging, after 0.01 to 0.02 s instead of 15.1 s (measured, 3 to 4 runs a side on a real server with stand-in AI programs). When both start normally, the difference is a fraction of a second.
