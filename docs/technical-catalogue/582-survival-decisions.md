# Pull request 582 — Verify Survival decisions and recover interrupted actions

**Problem:** The bot could back away from one skeleton and expose itself to the other.

**Solution:** Keep the shield pointed toward incoming fire while checking the next step for a drop.

**Result:** In matched two-skeleton rooms, injuries fell from 18 of 23 to zero of 23 and deaths from four to zero. Falls in a separate ledge test fell from 19 of 20 to zero of 20.

**Problem:** The bot could resume a task after the world had changed and act on stale information.

**Solution:** Recheck the goal, inventory and visible target before continuing. Invalidate a remembered water source when it becomes air.

**Result:** Interrupted tasks recovered in 11 of 11 controlled trials, up from zero. Replaying the same server observations reduced false water locations from four of four to zero of four. All four flowing-water controls still passed.
