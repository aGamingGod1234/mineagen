# Planning wool and beds in the Nether (#783)

- **Problem** Every colour of wool can come from other colours. The bot could spend so long trying those loops that every bot on the server had to wait, even with enough string to craft wool directly.
- **Solution** The planner stops following a recipe back into itself and tries blocked ingredients again when it finds a new source. It limits both the search and the work of listing ingredients.
- **Result** In 12 offline crafting checks, correct answers within 750 ms rose from 8 to 12. With eight string and one red dye, both orderings of white and red wool worked, up from one. All 4,497 plans in a separate three-inventory comparison stayed identical.
