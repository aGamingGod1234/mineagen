# PR #419: Water and dig practice rooms play at 120 ticks per second

- **Problem:** Practice rooms play in real time on paid cloud machines, so a 1.5-minute water room costs 1.5 machine-minutes per repeat, and speeding the game up risks changing how the bot plays.
- **Solution:** Run rooms whose waits are on the game clock at 120 ticks per second, but flip a room family only after a 10 vs 10 check at both rates shows the same passes, deaths and damage inside a margin written down beforehand.
- **Result:** Measured on cloud machines, 10 runs per rate: water rooms 35-42% faster, dig rooms 61% faster (2.55x, 68.6 to 25.5 machine-minutes per 10 runs), with identical pass counts and deaths. Three other room families failed the check and stay at 20 ticks per second.
