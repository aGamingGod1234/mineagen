# #476 Add test cards and a paired early-stopping verdict for A/B tests

- **Problem:** Every gameplay A/B played a fixed number of games or practice rooms decided in advance. A fix that obviously worked still had to finish 49 pairs, and a fix that did nothing still burned every game, at hundreds of model calls each. Some rounds were too small to ever give an answer.
- **Solution:** Each test now starts with a card that states its question, bar and budget. A paired sequential test then checks the score at fixed points, once per wave of machines, and stops as soon as the answer is clear, or clearly can't come.
- **Result:** Measured by replaying recorded A/Bs with 0 new model calls: the same verdicts with 10-85% fewer runs where the runs could support one (most 54-85%). The 22 Nov save-point round would have needed 36 of its 156 games, about 58k fewer model calls. There was no false pass in planned order, and 0-2% across shuffled orders of same-build comparisons.
