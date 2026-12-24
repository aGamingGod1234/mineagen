# The bot picks up a drop that fell behind the edge of a hole (#662)

- **Problem:** the bot cut a log, watched it fall and then stood next to the hole doing nothing, about once in 45 tries when the server stuttered.
- **Solution:** it now works out where a falling item must have landed, instead of waiting at the place where it last saw it.
- **Result:** items behind the edge of a hole picked up: 7 of 36 before, 36 of 36 after (measured, same machine, side by side). Rare in full games: at most 4 of 1,223 pick-ups.
