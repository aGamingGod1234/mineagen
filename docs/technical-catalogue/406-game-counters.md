# #406 Scored games count refused and replaced model calls, unasked body minutes and odd play per hour

- **Problem:** to know how often our safety code overrules the AI, or how often the bot wanders off from a lit portal, someone had to read thousands of log lines per game by hand.
- **Solution:** the game scorer now reads the AI's decision log and the once-a-second body samples, and fills in a card of counts for every game automatically.
- **Result:** measured on 31 full games (about 53 hours of play). 9 of 9 hand-counted totals reproduced exactly or within 0.5%, and death outcomes matched 12 of 13. A game's card now costs about 30 s of scoring instead of an audit pass.
