# Pull request #448 — JavaScript programs for live play

**Problem** — During a search the player needs to see what changed after each move. A program that keeps walking after a hit can take control away from the player at the worst moment.

**Solution** — The player can write a loop in an isolated JavaScript engine. The coordinator checks each request, waits for Minecraft to confirm the move, refreshes the view and hands control back on danger.

**Result** — In a simulated interruption, the first implementation lost the outcome of the move in progress in both cases tested. The revised version kept exactly one receipt in 2 of 2 cases, whether the move finished or was cancelled. Neither case started the next move.
