# #400 The bot no longer walks into pillager outposts to loot their chest

- **Problem:** after the bot spotted a pillager outpost, the planner kept offering the outpost's chest as a cheap place to get logs and iron, because it priced the walk and not the pillagers guarding it. In one 6 Dec game the bot went for it again and again and 7 of its 10 deaths were pillager-linked.
- **Solution:** outposts join bastions, fortresses and the other guarded structures that the loot list leaves out on purpose.
- **Result:** replaying that game's 889 recorded moments after the sighting through the loot list, the outpost was offered at 889 before and 0 after (measured, deterministic replay). The effect on deaths is not measured in fresh games yet.
