# PR #420: A shield is made from held wood instead of saving planks for spare pickaxes

- **Problem:** the bot carried everything for a shield except enough planks. It was saving wood for pickaxes it already had spares of, so the shield never got made.
- **Solution:** a shield now saves wood for at most one more pickaxe, and none when a spare pickaxe is already in the pack.
- **Result:** in practice rooms built from that game's inventory, shields made on its own went from 0 of 20 to 18 of 20 (measured, 10 seeds per room), with pickaxes still made 9 of 10 in both arms.
