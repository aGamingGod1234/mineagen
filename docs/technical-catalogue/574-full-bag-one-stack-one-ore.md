# PR 574: full bag, one spare stack for one ore, and pick up the ore a dig ends on

- **Problem:** With a full bag, the bot promised one spare stack to two different ores. It broke both and could only pick up one. When the last block of a dig was an ore, it broke that too and walked off without it.
- **Solution:** Before breaking an ore, set aside the stacks already promised, then see what is left. A dig that ends beside a promised ore waits up to 2 seconds for it, and any danger ends the wait.
- **Result:** The three practice rooms for these faults went from 0 of 3 to 3 of 3, one try each (measured, no AI).
