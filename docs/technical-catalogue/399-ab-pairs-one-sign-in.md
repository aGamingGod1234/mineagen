# #399 Checkpoint batch: both versions of an A/B repeat play one world on one sign-in

- **Problem:** Our A/B tests played the old and new bot on different AI sign-ins. One sign-in could be four times slower than the other, so a "win" could just be luck of the draw. Game records also never said which code had played.
- **Solution:** Both versions of every test world now play on the same sign-in, take turns going first, and move together if a sign-in goes slow. Every game record names its commit, model and provider.
- **Result:** pairs on different sign-ins went from 4 of 4 to 0 of 4 in a planning check, and 0 of 2 split in a live 4-game batch; records naming their commit went from 0 of 31 to all (measured).
