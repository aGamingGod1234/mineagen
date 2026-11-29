# PR 320: Help the agent collect seven blaze rods from cover

- **Problem:** A route to the spawner's horizontal position could end on stairs below the deck, leaving the agent unable to collect rods from cover.
- **Solution:** Route to the deck at the correct height, fight from a covered doorway, and make short shielded trips to collect drops.
- **Result:** In a paired live test, the baseline finished with zero rods and one death. The candidate collected seven and handed control back alive from cover in 5.99 minutes. The local roof fixture retained seven in 8.5 minutes with zero deaths.
