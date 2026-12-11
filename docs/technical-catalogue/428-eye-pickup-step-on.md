# #428 Eye pickup steps onto the eye where it lies when the walk stops short of it

- **Problem:** the bot walked over to an eye of ender it had thrown but stopped just short, and when it stepped closer it aimed for where it had last seen the eye, still in mid-air, so it overshot the spot where the eye landed.
- **Solution:** step onto the eye only where it is seen lying on the ground, looking down once to find it.
- **Result:** eyes picked up in practice rooms 39 of 39 with the change v 0 of 31 without it; the first version without the ground check picked 29 of 32 and 4 of 6 at a water edge (measured, 92 room runs).
