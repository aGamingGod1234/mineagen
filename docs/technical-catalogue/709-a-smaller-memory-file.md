# #709 The bot's saved memory is about 70% smaller

- **Problem:** The bot keeps a file of what it has seen, so a restart does not make it forget. The whole file is written again after every action, and late in a long game it is about 1 MB. Most of that was the same few notes, such as "this is a log" or "an axe mines this", written out again for each of the 1,024 blocks it remembers.
- **Solution:** Each set of notes is saved once in a list, and every block only says which place in the list is its own. The file is still written after every action and holds the same facts, and files saved before still open.
- **Result:** About 70% smaller. In a second count on five older saves, writing each set of notes once took them from 859 to 1,058 KB down to 267 to 328 KB, which is 64 to 73% less. That count worked the new size out from the saved files and did not run the new code; the change's own measurement on 8 other finished games agrees, with 71 to 76% less.
