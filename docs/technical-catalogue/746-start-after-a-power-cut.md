# The AI starts again after a power cut (#746)

- **Problem:** Two programs work together: Minecraft, and the AI program that steers the bots. Minecraft keeps a note of which AI program it started, so that a crash never leaves two of them steering the same bots. After a power cut or a hard stop both are gone, but the note stays, and it read "still running". The AI refused to start until someone found and deleted a file.
- **Solution:** The note is now checked against what really runs: the program itself, the one that watches it, and everything they started. Only when none of them is alive is the note cleared. Anything alive, or anything that can't be told, still keeps the AI from starting twice.
- **Result:** Measured with a check that leaves such a note behind and ends both programs: before, the AI could not start again; after, it starts. The checks that a living program is never taken for gone pass before and after.
