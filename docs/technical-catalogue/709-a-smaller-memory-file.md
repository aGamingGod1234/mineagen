# #709 The bot's saved memory is about 70% smaller

- **Problem:** The bot keeps a file of what it has seen, so a restart does not make it forget. The whole file is written again after every action, and late in a long game it is about 1 MB. Most of that was the same few notes, such as "this is a log" or "an axe mines this", written out again for each of the 1,024 blocks it remembers.
- **Solution:** Each set of notes is saved once in a list, and every block only says which place in the list is its own. The file is still written after every action and holds the same facts, and files saved before still open.
- **Result:** About 70% smaller. Measured on the saves of 8 finished games, old code and new code on the same file: 989 to 1,171 KB before and 259 to 319 KB after. A second count on five older saves agrees, with 64 to 73% less; it worked the new size out from the files and did not run the new code.
