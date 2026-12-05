# PR #357: Stop the bot walking off unseen Nether ledges toward a far, lower target

- **Problem:** in the Nether the bot could walk off a ledge into darkness because its destination, far away across a lava sea, was lower than its feet. "The target is downhill" was enough to excuse stepping somewhere it had never seen.
- **Solution:** the edge guard now accepts an unseen drop in the Nether only when it is the landing of the step the route is taking right now (at most 3 down, 1.5 across), and it tells the bot when it stops it at an edge.
- **Result:** in 9 decision checks, far, lower targets are refused and near planned landings allowed (measured, unit test). Practice rooms were identical, 20 of 25 runs in both builds with 0 deaths (measured). The bot was told why it stopped in 3 of 3 raw-key edge walks, against 0 of 3 before (measured). This lead covers an estimated 1 to 3 of 23 Nether deaths (estimated from death traces and film logs), so no death reduction is claimed.
