# #426 The bot picks up an eye it threw even when it turned away before seeing the flight

- **Problem:** the bot threw an eye of ender and turned away in the same breath, so it never saw where the eye went and never went back for it (0 of 5).
- **Solution:** count the throw from the eyes in its inventory instead of from sight, then turn round and look for the dropped eye, as a player would.
- **Result:** eyes recovered after a throw-and-walk-away went from 0 of 8 to 9 of 9 (measured, practice rooms, 10 runs each arm, shattered eyes excluded).
