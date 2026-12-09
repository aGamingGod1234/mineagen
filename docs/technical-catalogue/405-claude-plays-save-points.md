# #405 Claude can play save-point games and AI rooms, and decision tests accept several right answers

- **Problem:** Our cost guard, which checks every request before it reaches the model, refused every request from the newest Claude Code, so a Claude game ran its whole window without one answer.
  **Solution:** Taught the guard the two new request parts (a text-only system note and hidden thinking) while keeping its byte-counted cost cap.
  **Result:** refused requests 100 of 100 before, 0 after; a full Claude game then killed the dragon in 39.8 min for about $20 (measured, one game).
- **Problem:** Long "go get" game calls were cut off by Claude Code at 10 minutes and reported to the model as failures while the bot kept working.
  **Solution:** The tool timeout is now computed from the game's own longest call and turn limits plus a margin.
  **Result:** limit 600 s before, above the 900 s longest call and 15-minute turn after (from the code's ceilings, not a timed run).
- **Problem:** Grading decisions with one right answer counts a sound but different choice as a mistake, which hides each model's style.
  **Solution:** Moments carry a menu of acceptable options; two blind classifiers from different model families name the option taken, and only agreed labels count.
  **Result:** pilot classifiers agreed on 18 of 22 labels (measured), with no labelling bug in a 32-label hand check.

