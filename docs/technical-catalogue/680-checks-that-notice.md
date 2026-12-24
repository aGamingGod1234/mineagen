# #680 Check pushes, falls, arrows and bow shots against a second way of working them out

- **Problem:** Thousands of checks passed, but nobody knew whether they would notice a mistake. Many could not: a sum with a plus where a minus belongs still gave the right answer, because the test worlds sat at position 0,0.
- **Solution:** A tool breaks the code on purpose, one spot at a time, and plays the checks that run that spot. Where nothing noticed, new checks work out the answer a second, simpler way, such as flying an arrow in tiny steps, and play the same scene far away from 0,0.
- **Result:** Of the same 274 breaks in the code for pushes, falls, arrows, bow shots and running out of air, 232 are noticed, against 131 before; of the same 76 on the AI's side, 64 against 44 (measured, one run each). Fake breaks that change nothing raised no alarm in these files. Some of the breaks still missed cannot change an answer.
