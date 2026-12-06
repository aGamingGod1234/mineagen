# #393 After a death the bot is told which ground near the death spot it cannot see

- **Problem:** After dying, the bot went back for its gear, picked up what lay in plain view and reported the rest as lost. A shield that fell into a nook behind a stone block was "not found" in most games, though it was only a few steps away.
- **Solution:** Near the death spot, the game now tells the bot which floor around it is hidden from where it stands and what is blocking the view, for example "3 of 70 floor cells out of sight, nearest behind stone". There is no rule telling it where to walk. Knowing which ground it has not seen, the bot goes and looks.
- **Result:** The shield came back in 20 of 20 practice games, against 7 of 20 before. The whole kit came back in 19 of 20, against 7 of 20. Stacks recovered went from 86 to 99 of 100, with no extra deaths and slightly fewer model calls (median 29.5 against 31.5). These were measured over 20 AI room games per side.
