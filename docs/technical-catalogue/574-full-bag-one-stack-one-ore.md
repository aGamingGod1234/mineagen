# PR 574: full bag, one spare stack for one ore, and pick up the ore a dig ends on

- **Problem:** With a full bag, the bot promised one spare stack to two different ores. It broke both and could only pick up one. When the last block of a dig was an ore, it broke that too and walked off without it.
- **Solution:** Before breaking an ore, set aside the stacks already promised, then see what is left. A dig that ends beside a promised ore waits up to 2 seconds for it, and leans toward it if it rolled just out of reach. Any danger ends the wait.
- **Result:** The 14 practice rooms where a full bag used to lose something went from 0 of 28 tries to 48 of 48. The 5 rooms where nothing should change still pass (measured, no AI).
