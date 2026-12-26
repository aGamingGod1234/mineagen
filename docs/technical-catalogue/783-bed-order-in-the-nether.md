# Refuse an order for a bed in the Nether at once instead of planning for ever (#783)

- **Problem:** Some orders made the bot's planner think for ever: a bed in the Nether, where every colour of wool can only be made from another colour.
- **Solution:** When a search grows too big, the planner works out once which items can't be reached at all and leaves them out.
- **Result:** A white bed in the Nether: from not done after 20 seconds to an answer in 0.08 seconds. 146 items were stuck before, 0 after, and 0 of 4,303 other plans changed (all measured).
