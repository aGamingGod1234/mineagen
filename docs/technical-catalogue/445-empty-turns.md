# Pull request 445 · Pace empty turns when the player is standing still

**Problem**
A player hiding near lava could spend hundreds of turns saying and doing nothing while the game kept running.

**Solution**
Ignore countdowns and repeated sounds when checking for a changed world. After repeated silence, space out fresh checks while keeping danger warnings immediate.

**Result**
In six offline intervals the coordinator started 98 turns instead of 523, an 81% reduction. The median projected delay across 12 distinct commands was 1.09 seconds and the worst was 9.56 seconds. No live gameplay improvement has been measured.

The switch is off by default. With the switch off, all six intervals replayed at their original counts.
