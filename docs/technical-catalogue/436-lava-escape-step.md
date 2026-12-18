# PR #436: Lava escape steps out of one-deep pools and holds the AI's order until out


- **Problem:** A bot that fell into a one-deep lava pool could see dry ground only two blocks up, out of reach of a swimming jump. It swam at the ledge until it burned to death, 10 times out of 10.
- **Solution:** Like a player, it now puts a block into the lava beside itself and steps up, or digs a step into the wall if it has no block. It also keeps the AI's orders waiting until it is out.
- **Result:** In the rebuilt pool rooms, deaths among runs that counted under the rule set before the test fell from 10 of 18 to 0 of 10; counting every run that took lava damage, from 11 of 30 to 0 of 30. In the one-deep pool alone, 10 of 10 to 0 of 10 (measured, practice rooms with the recorded AI calls replayed and no model). Damage in the pool that both arms escape is unchanged: 12.3 against 12.0 per run.
