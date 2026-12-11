# #424 The bot picks up an eye of ender it threw itself

- **Problem:** the bot threw eyes of ender to find the stronghold, then walked off and left most of the dropped ones lying on the ground, so it often reached the end portal one or two eyes short.
- **Solution:** after any throw it makes itself, the bot watches the eye fly, walks to where it lands (no building, 45 s at most, and it stops for danger) and picks it up.
- **Result:** in practice rooms, eyes picked back up went from 0 of 36 to 29 of 30 (measured, 78 runs), at about 5-11 s per throw (measured). In real games about 22 of 45 thrown eyes had been left on the ground (estimated from 8 recorded games).
