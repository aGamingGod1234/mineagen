# #403 Count portals lit with flint and steel

- **Problem:** The scorer only counted a portal as lit when the bot's build skill said so. When the bot built the frame by pouring water on lava and lit it with flint and steel, the scorer thought no portal was ever lit.
- **Solution:** The scorer also watches what the bot sees: the first time a lit portal block appears around it in the Overworld, that is when the portal was lit. It takes whichever source came first.
- **Result:** On 31 hand-checked games, the first lighting was dated right in 5 of 13 lit games before and 13 of 13 after, with 0 of 18 unlit games miscounted either way (measured by rescoring each game's saved records against a frozen hand count).
