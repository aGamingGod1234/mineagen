# #451 Let the bot dig one short Nether wall by hand after its last pickaxe breaks, on by default

- **Problem:** In the Nether, once the bot's last pickaxe broke, one short wall of netherrack or basalt could stop it for good, because travel refused to dig without a tool.
- **Solution:** Travel may now punch through one two-high column of common Nether rock by hand, with strict limits on which blocks and how many.
- **Result:** Measured in 20 paired practice runs: the bot got past the wall 0/20 times with the feature off and 20/20 with it on, with no deaths either way. Not yet measured in full games.
