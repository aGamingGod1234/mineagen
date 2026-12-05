# #359 Bots keep playing when the operator messages them mid-goal or the goal changes during cleanup

- **Problem:** messaging a bot mid-goal could end the goal. Its next wake was already near the size limit, the message did not fit, and the coordinator treated that as fatal.
- **Solution:** the oldest unread message gets its own reserved room in the wake, and later messages wait their turn instead of failing it.
- **Result:** a message at the limit is now delivered 2 of 2 times instead of failing the goal 2 of 2 times. Measured by unit tests at 10 bytes under the limit.

- **Problem:** a goal change that landed while a failed turn was cleaning up crashed the whole coordinator, so every bot stopped.
- **Solution:** the failure handler checks the goal again after the cleanup await, and the turn's promise can no longer reject unhandled.
- **Result:** the coordinator stayed up 3 of 3 times instead of crashing 3 of 3 times (replace, steer, mod-side fail). Measured by unit tests that hold the cleanup open.
